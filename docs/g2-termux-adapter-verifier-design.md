# G2 — Termux CreateDirectory Adapter and Exact-Target Verifier Design

Status: DESIGN PROPOSAL — no production adapter implemented
Decision basis: G2-ADR-001 and the Termux Private Filesystem CreateDirectory Test Card
Scope: one disposable child directory under one explicitly selected Termux-private fixture parent
Action: `atlas.files.create-directory` v1
Policy: `CREATE_ONLY`

## 1. Design objective

Implement one real Termux-backed CreateDirectory path without leaking Android, Intent, Termux, shell, or filesystem implementation details into the domain contract.

The adapter may report SUCCESS only when both conditions are established:
1. the atomic create operation for this execution returned an unambiguous success result; and
2. a Termux-side verification confirms that the exact expected target is a directory under the exact resolved parent.

A callback, service acceptance, zero exit code from an unrelated command, or mere existence after an ambiguous dispatch is not enough.

This is a controlled G2 prototype, not a final Filesystem adapter or canonical RootReference design.

## 2. Resource boundary and fixture

The first supported parent is one dedicated disposable directory under Termux private home, for example:

`$HOME/atlas-g2-createdirectory-fixture`

The app must not accept an arbitrary path string from the UI. The user explicitly selects the named G2 fixture as the parent context. That selection produces an opaque reference with:
- kind: `TERMUX_PATH`;
- provenance: `EXPLICIT_SELECTION`;
- reference ID: a stable fixture identifier, not a path.

The infrastructure resolver maps only that known reference ID to the configured fixture. It must reject unknown IDs, wrong kinds, non-explicit provenance, stale references, and any reference outside the approved fixture.

Before dispatch, Termux-side preflight must establish:
- fixture parent exists;
- it is a directory;
- it is writable by the Termux execution identity;
- its canonical resolved location remains within the approved fixture boundary.

The fixture parent is prepared separately and manually for the device test. CreateDirectory creates only one child beneath it. It must never create or clean up the fixture parent automatically.

The current `LocationKind`, `ParentLocationRef`, and opaque reference ID are prototype placeholders, not a finalized cross-resource reference schema.

## 3. Component responsibilities

### Domain

Existing domain responsibilities remain:
- validate a single child name and `CREATE_ONLY`;
- require explicit parent provenance;
- create and persist an execution ID before dispatch;
- retain the immutable request snapshot;
- model PREPARED, DISPATCHED, UNKNOWN, SUCCEEDED and FAILED;
- reject events correlated to another execution ID;
- never convert uncertainty into success or failure without evidence.

Domain must not parse Termux paths, construct Intents, invoke shell commands, or inspect Android permissions.

### Android/Termux infrastructure adapter

The adapter owns:
- RUN_COMMAND service/package/permission preflight;
- resolution of the approved opaque fixture reference;
- Termux-side parent preflight;
- safe invocation of fixed Termux executables;
- callback/result correlation by execution ID;
- mapping transport and process evidence into semantic events;
- independent exact-target verification;
- safe, bounded diagnostics.

The adapter must not accept a command string or executable name from UI/domain input.

### Repository and startup recovery

Room remains the durable execution source of truth. The request snapshot records the semantic parent reference, kind, provenance, child name and conflict policy. No shell command, raw callback token, environment variable, or credential is persisted.

Startup recovery continues to map PREPARED and DISPATCHED to UNKNOWN. It must not redispatch. UNKNOWN can only be reconciled by evidence tied to the original execution ID and exact request snapshot.

## 4. Safe CREATE_ONLY execution

Use a direct executable invocation through RUN_COMMAND, not a shell command assembled from user input.

Candidate operation:
- executable: the fixed Termux `mkdir` binary resolved by the adapter;
- arguments: `--` followed by the fully resolved absolute target path as a separate argument;
- working directory: fixed/known and not relied upon for target resolution.

The target path is constructed only after the opaque parent reference has been resolved and validated:
`canonicalParent + oneValidatedChildName`

The name is one argument. It is never concatenated into shell source. The `--` option terminator prevents a name/path beginning with a dash from being interpreted as an option.

Do not use `mkdir -p`. A single atomic `mkdir` must fail if the target already exists. A preflight existence check is useful for diagnostics but is not the conflict guarantee; the atomic create result is.

The exact executable path and argument behavior must be confirmed against the installed Termux version during adapter implementation. If direct executable invocation is unavailable, stop and revise the design rather than falling back to unsafe shell interpolation.

## 5. Exact-target verification

Verification is a separate Termux-side operation against the exact resolved target, not a broad directory listing and not an Atlas-side guess.

The verifier receives only adapter-derived values:
- canonical parent;
- exact expected child name;
- exact expected target path;
- original execution ID for correlation.

It must confirm:
1. the parent still resolves to the approved fixture;
2. the target resolves as the exact direct child of that parent;
3. the target exists and its filesystem type is directory (not a regular file or symlink);
4. the verification result belongs to the same execution ID.

Use a fixed Termux filesystem inspection executable with structured arguments (for example, a verified `stat` invocation); do not interpolate paths into shell source. The exact executable, flags, output format and symlink behavior must be validated on-device before implementation is considered complete.

A successful `mkdir` result followed by successful exact-target verification permits CompletionVerified → SUCCEEDED.

If the create operation reports an existing target, map it to CONFLICT. Never treat an existing directory as success and never modify it.

### Attribution rule for lost results

If dispatch may have occurred but the create result is lost, a later check that merely finds a directory is not proof that this execution created it. Another actor may have created the same target.

Therefore:
- successful correlated mkdir result + exact-target verification → SUCCEEDED;
- unambiguous mkdir conflict → FAILED/CONFLICT;
- proven pre-dispatch rejection → FAILED with the appropriate preflight/adapter category;
- lost/ambiguous dispatch or lost create result, even if the target now exists → remain UNKNOWN unless authoritative execution-specific evidence establishes attribution;
- target absent after an ambiguous dispatch → remain UNKNOWN unless non-execution is proven.

Do not add a marker file and call it transactional proof. A crash can occur between directory creation and marker creation. Do not blindly retry CREATE_ONLY to resolve ambiguity.

## 6. Event and state mapping

| Infrastructure evidence | Domain event | Result |
|---|---|---|
| Service/permission/package preflight proves no dispatch occurred | DispatchRejected (or pre-dispatch semantic failure) | FAILED |
| RUN_COMMAND accepted request | DispatchAccepted | DISPATCHED, not SUCCESS |
| Atomic mkdir returns success and exact verifier confirms target | CompletionVerified | SUCCEEDED |
| Atomic mkdir reports target already exists | CompletionFailed(CONFLICT) | FAILED |
| Permission or capability failure is proven before dispatch | DispatchRejected with semantic error | FAILED |
| Dispatch may have happened; receipt/result is missing or contradictory | OutcomeUncertain | UNKNOWN |
| Late correlated verified result for original execution | CompletionVerified / CompletionFailed | Reconcile UNKNOWN |
| Event has a different execution ID | no state change | unchanged |
| Duplicate or late event after terminal state | no state change | terminal state preserved |

The current domain reducer's semantic error taxonomy may need a narrowly scoped refinement before implementation so preflight failures and filesystem conflict retain distinct categories. Do not encode transport-specific Termux error strings as domain categories.

## 7. Callback and result channel

Callback and Termux result files are separate evidence channels, as established by Experiment 5. Neither is automatically authoritative for CreateDirectory until the adapter defines and tests its result contract.

Every dispatch/result must carry the original execution ID. Activity identity, request order, and a global “latest execution” preference are not correlation keys.

A callback can trigger result collection, but success still requires exact-target verification. A missing callback does not mean the command failed. Result files may support later reconciliation only if the result directory and record can be mapped unambiguously to the same execution ID and their contents are complete and validated.

The existing Experiment 5 SAF result-file path is a prototype capability for Termux command results. It is not, by itself, proof that the Room execution record was reconciled or that a directory was created by a particular execution.

## 8. Concurrency and duplicate prevention

The in-process coordinator lock is not a cross-process transaction.

Required behavior:
- persist PREPARED before adapter dispatch;
- atomically reserve execution ID in Room;
- rely on atomic `mkdir` for same-target CREATE_ONLY collision;
- ensure two concurrent same-name requests cannot both report success;
- correlate every callback and verification with its own execution ID;
- do not redispatch PREPARED, DISPATCHED or UNKNOWN after process restart;
- treat a stale Room revision update as a failed state transition, not as an applied event.

For concurrent requests targeting the same absent child, the expected filesystem result is one successful mkdir and one conflict. If the result channel cannot establish which execution won, preserve UNKNOWN for the ambiguous execution rather than inventing a winner.

## 9. Failure and security boundaries

Preflight must fail closed for:
- Termux missing or RUN_COMMAND service unavailable;
- permission absent;
- external-app policy rejection;
- wrong resource kind or provenance;
- unknown/stale parent reference;
- fixture path missing, not a directory, not writable, or outside the approved boundary;
- invalid child name;
- inability to establish safe argument passing.

Never:
- enable Termux external-app settings automatically;
- request broad storage access for this private-home test;
- use the current terminal working directory as an implicit parent;
- accept arbitrary shell source from UI/domain;
- log environment variables, credentials, unrelated stdout/stderr, or full directory listings;
- overwrite, rename, chmod, chown, recursively delete, or automatically clean up user data.

## 10. Implementation gates

Do not implement the adapter until the following design questions are resolved by evidence:
1. Exact RUN_COMMAND invocation for direct Termux executable plus argument array on the installed Termux version.
2. Exact service/permission/package-visibility preflight behavior on the target Android version.
3. Exact canonicalization and fixture-boundary enforcement strategy.
4. Exact Termux executable and output contract for directory-type verification, including symlink rejection.
5. Which callback/result-file fields are trustworthy and how they correlate to Room execution IDs.
6. How a completed create result is persisted before the app reports terminal success.
7. How late verification updates UNKNOWN without allowing stale/duplicate events to overwrite terminal state.

After these are resolved, implement infrastructure only, keep the Fake Adapter path intact, add contract/integration tests, and then execute the existing Termux Test Card on-device.

## 11. Required test mapping

The existing `g2-createdirectory-termux-test-card.md` remains the device acceptance authority. The implementation must at minimum prove:
- new absent child → one SUCCESS after exact verification;
- repeated same child → CONFLICT, existing target unchanged;
- invalid names and wrong parent kind/provenance → zero dispatches;
- missing permission/service → zero command dispatches;
- callback/result loss after possible dispatch → UNKNOWN, no retry;
- concurrent same-name requests → at most one SUCCESS;
- exact-target verifier rejects regular file, symlink, wrong parent and absent target;
- no result for one execution can update another execution's record.

A fake adapter test or successful APK build is not device evidence.

## 12. Current status and next action

The Room repository, schema v1, startup recovery and their CI tests are implemented. A first infrastructure implementation of the G2 Termux adapter, staged exact-target verification, and durable BroadcastReceiver result processing now exists on branch `g2/termux-createdirectory-adapter`. It is not yet merged, built, or device-validated.

The local Termux probes in §§13, 16 and 17 establish executable behavior in the Termux shell only. Experiment 5 establishes that the installed Atlas build previously passed RUN_COMMAND permission/service preflight and completed other RUN_COMMAND experiments. The new adapter's exact `realpath`/`test`/`mkdir`/`stat` RUN_COMMAND sequence still requires APK/device validation.

The adapter is deliberately restricted to the opaque reference `termux:g2-createdirectory-fixture:v1`, which resolves to `/data/data/com.termux/files/home/atlas-g2-createdirectory-fixture`. The user must prepare this exact disposable fixture manually before device acceptance tests; the adapter never creates or cleans up the parent.

Current implementation limits: callbacks advance a staged protocol and persist terminal outcomes through Room. If the process dies after one stage callback is consumed but before the next stage is dispatched, the record remains UNKNOWN; it is not automatically retried. The sequential path checks do not claim race-free protection against a hostile concurrent filesystem mutator. The Fake adapter path remains unchanged.

Next: compile and run the new parser/unit tests, fix any build failures, then validate the exact staged RUN_COMMAND sequence on-device using the existing TCD card. Do not claim a successful device CreateDirectory until TCD evidence is captured.

End.


## 13. On-device Termux executable behavior evidence

Date: 2026-10-31

The user ran a local probe in the installed Termux shell. This was a direct shell test of the Termux executables; it did not invoke Atlas, Android intents, or the RUN_COMMAND service.

Environment and executable paths previously reported by the same Termux session:

- `PREFIX=/data/data/com.termux/files/usr`
- `mkdir=/data/data/com.termux/files/usr/bin/mkdir`
- `stat=/data/data/com.termux/files/usr/bin/stat`
- `$HOME` was confirmed as a directory.

Probe output:

```text
CREATE=OK
CONFLICT=OK
/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S/child = directory
/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S/regular-file = regular file
/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S/symlink = symbolic link
PROBE=/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S
```

What this evidence establishes:

1. Invoking `mkdir -- "$P/child"` created the absent child directory.
2. Repeating the same non-recursive mkdir against that target failed, which the probe correctly recorded as `CONFLICT=OK`. This supports the required fail-if-exists behavior for CREATE_ONLY.
3. `stat -c '%n = %F' --` distinguished the created directory, a regular file, and a symbolic link using the expected type labels.
4. The probe's temporary fixture remains at `/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S`; it was not removed.

Limitations:

- This validates local Termux command behavior only. It does not prove that Atlas can invoke these executables through RUN_COMMAND.
- It does not validate canonical-path containment, adversarial symlink races, callback/result correlation, service resolution, Android package visibility, or permission state.
- The `stat` output is suitable evidence for a prototype verifier, but the adapter must still define a bounded, unambiguous machine-readable result contract and handle command/result failure as UNKNOWN when dispatch may have occurred.
- The exact binary paths above are observed in this user's current Termux installation and must not be assumed portable to every Termux installation.



## 14. RUN_COMMAND policy and manifest preflight evidence

Date: 2026-10-31

The user inspected the effective Termux setting with a read-only parser. Observed output:

```text
ALLOW_EXTERNAL_APPS=true
```

This confirms that the effective `allow-external-apps` value in the user's current `$HOME/.termux/termux.properties` is `true`. No setting was changed as part of this check.

The current `app/src/main/AndroidManifest.xml` on `main` was also inspected. It declares:

- `<uses-permission android:name="com.termux.permission.RUN_COMMAND" />`
- package visibility for `com.termux` under `<queries>`.

These are manifest declarations, not proof of runtime permission grant or service resolution.

The first two items above are no longer classified as unverified for the historical Experiment 5 installation/run: the recorded successful dispatches, callback receipts, and result-file writes could not have occurred through the implemented guarded dispatch path unless the service resolved and the runtime permission check passed at that time.

The current installed-build state should not be re-queried manually unless the app installation, package identity, permission state, or Termux installation has changed. The source-level preflight and historical successful device evidence are recorded in §15.


## 15. Cross-check against Experiment 5 and existing RUN_COMMAND implementation

The repository's existing Experiment 5 report (`docs/experiment-05-result-recovery.md`) records successful Termux dispatches on 2026-10-30, including callback receipt and callback-independent recovery from Termux result files after Atlas restarted.

The current `MainActivity.kt` dispatch path was inspected. Before dispatch it:
- resolves the explicit `com.termux.app.RunCommandService` component;
- checks `checkSelfPermission("com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED`;
- returns without dispatch if either preflight check fails;
- starts the service only after both checks pass.

The same implementation supplies the fixed RUN_COMMAND executable path, argument array, callback PendingIntent and per-execution result directory. The recorded Experiment 5 successful executions therefore establish that, for the tested installed Atlas build and Termux installation at that time:
1. the RUN_COMMAND permission check passed;
2. the RUN_COMMAND service resolved;
3. Termux accepted and executed the requests sufficiently to produce the recorded callbacks and result files.

This is stronger than merely seeing the permission in Android settings. Asking the user to manually inspect the permission again was unnecessary and is withdrawn.

Scope limits remain: Experiment 5 validates the existing prototype commands and result-recovery path, not the future CreateDirectory adapter's mkdir/stat command contract, its path resolver, or its exact-target verifier. Revalidate service/permission only if the installed app/Termux environment changes or a new preflight failure is observed.



## 16. On-device canonicalization behavior evidence

Date: 2026-10-31

The user ran the following read-only checks in the same Termux probe fixture:

```sh
command -v realpath
realpath -e "$HOME/atlas-g2-probe.2dZs6S/child"
realpath -e "$HOME/atlas-g2-probe.2dZs6S/symlink"
stat -c '%F' -- "$HOME/atlas-g2-probe.2dZs6S/symlink"
```

Observed output, in command order:

```text
/data/data/com.termux/files/usr/bin/realpath
/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S/child
/data/data/com.termux/files/home/atlas-g2-probe.2dZs6S/child
symbolic link
```

What this establishes:

1. `realpath` is available at `/data/data/com.termux/files/usr/bin/realpath` in the tested Termux installation.
2. `realpath -e` resolves the existing `child` directory to its canonical absolute path.
3. `realpath -e` on the symlink returns the canonical path of its target, which is the same `child` directory.
4. Plain `stat -c '%F' --` on the symlink itself reports `symbolic link`, so the verifier can distinguish the link object from its resolved target when it uses `stat` on the original target path.

This supports a resolver design that canonicalizes the selected fixture parent and compares it against the one exact approved fixture path, while separately using non-dereferencing `stat` to reject a target that is itself a symlink.

Limitations:

- This probe used an existing directory and symlink. It does not establish behavior for missing paths, permission failures, malformed paths, or a symlink swapped concurrently between preflight and create.
- `realpath` followed by a later `mkdir` is not an atomic filesystem transaction. The implementation must keep the scope restricted to the one fixed, app-prepared fixture and must not claim protection against a hostile concurrent actor able to mutate that fixture between checks.
- Before adapter completion, tests must cover exact fixture-path comparison, symlinked fixture rejection, absent target handling, and the `stat` output parser. If the required threat model includes hostile concurrent mutation of the Termux home, this command-based design is insufficient and must be revised rather than described as race-free.


## 17. On-device executable and writeability preflight evidence

Date: 2026-10-31

The user ran:

```sh
ls -l "$PREFIX/bin/test"; "$PREFIX/bin/test" -w "$HOME/atlas-g2-probe.2dZs6S" && echo WRITABLE || echo NOT_WRITABLE
```

Observed output:

```text
lrwxrwxrwx. 1 u0_a580 u0_a580 9 Jun 26 13:32 /data/data/com.termux/files/usr/bin/test -> coreutils
WRITABLE
```

This establishes that the tested Termux installation exposes `test` at `$PREFIX/bin/test` (a symlink to `coreutils`) and that the current Termux identity can write to the exact probe fixture directory.

Limitations: this is local shell evidence for this one fixture and current Termux identity. It does not prove that the future Atlas RUN_COMMAND process can execute `test`, nor that other paths are writable. The adapter must use the fixed observed executable path only after its own RUN_COMMAND preflight and must treat an ambiguous command result as uncertainty.


## 18. Initial adapter implementation (feature branch)

Date: 2026-10-31

Branch: `g2/termux-createdirectory-adapter`

Initial implementation files:

- `app/src/main/java/org/atlas/prototype/infrastructure/termux/TermuxCreateDirectoryAdapter.kt`
- `app/src/main/java/org/atlas/prototype/TermuxResultReceiver.kt` (G2 callback route; existing Experiment 5 receiver path retained)
- `app/src/main/java/org/atlas/prototype/AtlasPrototypeApplication.kt` (application composition root and serialized database executor)
- `app/src/main/java/org/atlas/prototype/presentation/createdirectory/AsyncCreateDirectoryPresenter.kt` (presentation boundary; UI does not call the coordinator or repository directly)
- `app/src/test/java/org/atlas/prototype/infrastructure/termux/TermuxCommandResultParserTest.kt`
- `.github/workflows/g2-termux-adapter.yml`

Protocol stages use fixed executable paths and argument arrays; no shell command string is assembled:

1. `realpath -e -- <fixed fixture parent>`; returned canonical path must equal the one approved fixture path.
2. `test -d <parent>`.
3. `test -w <parent>`.
4. `mkdir -- <exact target>` (single non-recursive CREATE_ONLY operation).
5. `stat -c %F -- <exact target>`; only the exact `directory` type after a successful mkdir permits SUCCEEDED.
6. If mkdir fails, a separate stat classifies an already-existing filesystem object as CONFLICT; otherwise the result is a filesystem failure.

Each stage receives a fresh SAF result directory and an explicit mutable PendingIntent whose data URI and extras carry the original execution ID, phase and result-directory ID. The non-exported receiver prefers the correlated callback payload, falls back to the per-stage SAF result files when required stdout/exit evidence is absent, and advances the next stage on the application's serialized database executor. Terminal state transitions are applied through the existing domain reducer and Room repository. Dispatch receipts can carry semantic `ActionError` values; the reducer preserves INVALID_INPUT, CAPABILITY_UNAVAILABLE and PERMISSION_DENIED instead of collapsing every preflight rejection into ADAPTER_REJECTED. A missing or malformed result becomes UNKNOWN. Each dispatched phase has a 30-second watchdog that moves a stalled non-terminal execution to UNKNOWN; a later correlated authoritative result may still reconcile it.

Important validation still outstanding:

- Compile and unit-test the implementation; this branch workflow is configured to run `testDebugUnitTest` and `assembleDebug` on feature-branch changes.
- Verify that the Termux result-file writer accepts the exact per-stage SAF directories and that callbacks arrive with files complete.
- Prepare the fixed disposable fixture path manually and execute TCD-01/TCD-02 plus failure and callback-loss cases.
- Review the race window between `realpath`/preflight and `mkdir`; no atomic no-symlink traversal guarantee is claimed.
- The UI submits through `AsyncCreateDirectoryPresenter` on the application's serialized executor. The adapter performs SAF result-folder creation and the Android service-start call synchronously within that background task, so `Accepted` is returned only after the start call succeeds. Never invoke synchronous Room repository operations from the UI thread.


## 19. CI build evidence

Date: 2026-10-31

Workflow run: `41228527449`

Built commit: `af4e6fa2ba2f71fc7aac5b6d6bcfb13ed9f3f572`

Results:

- `testDebugUnitTest`: SUCCESS
- `assembleDebug` with the repository's stable Atlas signing key: SUCCESS
- Artifact upload: SUCCESS

Artifact: `atlas-g2-termux-adapter-apk` (9,291,259 bytes; ZIP SHA-256 `cc824df276505fa9e6dcc75f9498f03675aa4b9735a2a1d2a496d352cd93f7e1`)

Artifact is available from GitHub Actions run `41228527449` and expires 2026-11-07. The feature branch is still a draft PR and has not been merged. A successful CI build is not device acceptance; the Termux TCD tests remain outstanding.
