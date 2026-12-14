# G2 Test Card — Termux Private Filesystem CreateDirectory

C2-E one-phase PARENT_PREFLIGHT implementation and Robolectric test: CI PASS in manual run [#49418807892](https://github.com/operaboys/Atlas-Prototype/actions/runs/49418807892) on workflow HEAD `c107215684c6742de5a1382030a0eac0a4392738`; code-under-test SHA `e7e10e251257dcc43203d8d0fac550678180ab64`. A follow-up device-gate activation is now committed in `MainActivity.kt` (commit `7989a58e93d53e99fac608a9c4c86ee4db28fc4b`) and runtime boundary comments were clarified (commit `8e9bb67c4f4bd22b9c8998ff0f510c39312df481`). The current branch tip after this Test Card update is documentation-only; code activation remains limited to the explicit one-phase PARENT_PREFLIGHT button. The adapter sends one read-only probe to the fixed fixture parent, checks whether the generated target already exists, and writes its correlated result marker into one SAF result directory. It does not create the target. Callback-driven CREATE/VERIFY advancement remains disabled (`PHASE_ADVANCEMENT_ENABLED=false`). No device RUN_COMMAND has yet been sent. The manual Build APK workflow on the current HEAD runs both `testDebugUnitTest` and `assembleDebug`; one run covers activation-code unit CI and produces the installable APK.

Previous evidence remains scoped: C2-C unit/Robolectric CI passed in manual run [49390548307](https://github.com/operaboys/Atlas-Prototype/actions/runs/49390548307) on exact tested branch HEAD `64662251dc6ebee8e13eebb01981e00a79890bb7`; artifact `room-schema-v2` ID `16809825483`, SHA-256 `6cde7d61cb1f0a41f2e245fd73af2ced3f8ea44c3fa9d98c0013dd3cde96367c`. This validates C2-C only. C2-D read-only device preflight passed on 2026-12-15; it did not send RUN_COMMAND or create files. The device-gate activation commits have not yet passed CI; live SAF-provider behavior, actual device RUN_COMMAND dispatch, mutating CREATE and full device acceptance remain unproven.

Status: NOT READY FOR DEVICE EXECUTION.
Current evidence: Phase B, C1, C2-A, C2-B and SAF tri-state hardening have their previously recorded unit-CI evidence. SAF hardening run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) covers exact SHA `42f3ae735ed42f7b3678e80586e36ecdfa4956f5` only; it predates C2-C. C2-C runtime source/test commits are `1c2c462e23d491340dd24f58c9b1c3225c5386df` and `83a7a2a5f4da8a45ff7559a3c43fd219569fcfd5`; manual unit CI is PASS on the exact branch HEAD. C2-C performs no G2 RUN_COMMAND or mutating CREATE and is not device acceptance.
SAF hardening CI evidence (2026-12-14): manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact branch HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5` (event `workflow_dispatch`, job `domain-tests`, attempt 1) completed successfully. Logs confirm KSP, Kotlin/Java main and unit-test compilation, and `testDebugUnitTest` all completed; Gradle reported `BUILD SUCCESSFUL` (25 actionable tasks). Artifact `room-schema-v2` ID `16804223326`, size 4,965 bytes, SHA-256 `2f87d1ef8da50174a93b3d8ab3928ebe812220ee512e17675c41448e50779f5a` was uploaded. This validates the SAF hardening unit/Robolectric test suite on this exact SHA; it is not live SAF-provider or device acceptance and does not prove real Termux RUN_COMMAND dispatch, Application/UI/startup wiring, or C2-C integration.

Current SAF hardening follow-up (2026-12-14): commits `3b0f733f88bebb680cb73d777c7ddcc372768d61` and `15a88cf62fb646b354761db3cedf74e89a84b4a7` add tri-state exact-document lookup. The selected parent must first be confirmed as an existing directory; the exact target is created only after its query returns the explicit `FileNotFoundException` not-found signal (`DEFINITIVELY_MISSING`). Null cursor, empty/malformed/multi-row cursor, and provider/security errors are `UNKNOWN` and must not create anything. Source commit: `3b0f733f88bebb680cb73d777c7ddcc372768d61`; test commit: `15a88cf62fb646b354761db3cedf74e89a84b4a7`. The current branch tip contains these source/test commits; CI for this follow-up passed in manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`; see current evidence below. Earlier run #49369193281 validates pre-hardening SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792` only. These are Robolectric/unit tests with injected SAF operations, not live-provider or device acceptance. Application wiring and actual Termux dispatch remain out of scope.

Decision: G2-ADR-001 plus accepted G2 callback/recovery contracts (2026-12-06).
Target: disposable directory under Termux private home.
Action: atlas.files.create-directory v1
Policy: CREATE_ONLY
Adapter candidate: Termux RUN_COMMAND

## 1. Objective

Prove one real semantic CreateDirectory Action can create exactly one child directory under an explicitly identified Termux-private parent, report a structured result, and independently verify the postcondition. This card does not validate SAF, Android shared storage, Project roots, or the complete Filesystem capability.

## 2. Safety boundaries

- Use only a dedicated disposable test parent, e.g. `$HOME/atlas-g2-createdirectory-fixture`.
- Never target the user's existing Project, home root itself, shared storage, or personal files.
- The adapter must not run `rm`, overwrite, rename, chmod, chown, or recursive cleanup.
- The adapter must not change Termux settings, permissions, or Android security configuration.
- The directory name is a single argument, never shell source.
- No arbitrary command string may come from UI/domain input.
- Do not log environment variables, credentials, full home listings, or unrelated file contents.
- Cleanup, if desired, is a separate manually reviewed Termux command after evidence capture.

## 3. Preconditions

Record before each run:
- device model and Android version/API;
- Atlas Prototype build/commit;
- Termux version (the C2-A result-directory transport requires Termux 0.115.0 or newer);
- Termux RUN_COMMAND service resolution result;
- Atlas `com.termux.permission.RUN_COMMAND` grant state;
- Termux external-app allowance state, checked manually in Termux settings only. Atlas cannot preflight this private Termux property; do not read or modify it automatically.
- Termux's own Storage permission for the external result path `/storage/emulated/0/Documents/AtlasResults`; verify manually in Android App Info. Atlas cannot infer or change Termux's storage permission.
- exact disposable parent path;
- parent exists and is a directory;
- parent is writable by Termux;
- no child with the test target name exists for the success case.

If any precondition fails, stop before a mutating CREATE dispatch and record the specific reason. A read-only preflight dispatch, if used, must be counted separately as described in TCD-05.

## 4. Parent reference fixture

For this first spike, use a Termux-specific opaque reference whose resolver maps only to the explicitly configured disposable fixture parent. Do not accept a raw arbitrary path from the UI as a command argument.

The resolver must:
- enforce `LocationKind.TERMUX_PATH`;
- require `ContextProvenance.EXPLICIT_SELECTION`;
- canonicalize/resolve the fixture parent inside the Termux adapter;
- reject empty, relative, traversal-containing, or out-of-fixture references;
- verify the resolved parent exists, is a directory, and is writable before create dispatch;
- never fall back to current working directory or inferred terminal context.

This fixture resolver is experimental. It is not the final Project RootReference contract.

## 5. Execution contract

- UI invokes Presenter/Action only.
- Domain validates one child name and CREATE_ONLY.
- C2-A transport preflight checks Termux package/service resolution, exported RUN_COMMAND permission contract, Termux version 0.115.0+ and Atlas's RUN_COMMAND permission grant. Package visibility is declared in the existing manifest. The explicit parent remains fixture-bound.
- Termux's `allow-external-apps` policy is evaluated by Termux after IPC; a callback without the registered result marker remains UNKNOWN, not a proven failure.
- The C2-A transport builds an explicit RUN_COMMAND Intent with a fixed executable, a String[] argument vector, working directory, result directory and callback PendingIntent. C2-E adds an explicit one-shot `PARENT_PREFLIGHT`-only entrypoint through the G2 runtime graph. It allocates a per-phase SAF result directory and sends no CREATE/VERIFY phase; the MainActivity dispatch control remains locked by `G2_DEVICE_DISPATCH_ENABLED=false`, so no device G2 RUN_COMMAND has been sent.
- A unique executionId correlates dispatch and result.
- Each RUN_COMMAND phase is correlated by the accepted tuple `(executionId, phase, resultDirectoryId)`.
- The expected phase and resultDirectoryId must be durably recorded in the isolated G2 persistence store before that phase is dispatched.
- Receiver validates action, all tuple fields, and the persisted expected phase before cancelling timeout, reading result, updating projection, or dispatching a next phase.
- Adapter verifies the postcondition in Termux's authoritative filesystem namespace.
- SUCCESS only after a valid CREATE result and exact-target verification confirm the child is a directory under the intended parent.
- Existing target maps to CONFLICT; no overwrite or reuse.
- If command may have run but result/verification is unavailable, return UNKNOWN.
- A missing callback alone is not proof of failure.

## 6. Test cases

| ID | Scenario | Expected Action outcome | Required evidence |
|---|---|---|---|
| TCD-01 | New absent child | SUCCESS | Termux-side `test -d` or equivalent confirms exact child; independent check after Action |
| TCD-02 | Same child repeated | FAILURE / CONFLICT | Existing directory remains unchanged; second call does not report success |
| TCD-03 | Existing regular file at target | FAILURE / CONFLICT | File remains a file; contents/hash unchanged |
| TCD-04 | Invalid names: empty, `.`, `..`, slash, backslash, control chars | FAILURE / INVALID_INPUT | Both RUN_COMMAND transport dispatch count and mutating CREATE dispatch count are zero; no filesystem mutation |
| TCD-05 | Parent missing | FAILURE only when absence is definitive; otherwise UNKNOWN | Read-only preflight RUN_COMMAND may occur; mutating CREATE/mkdir dispatch count must be exactly zero; no filesystem mutation. Report transport and mutating dispatch counters separately |
| TCD-06 | Parent not writable / permission denied | FAILURE / PERMISSION_DENIED or FILESYSTEM_FAILURE with precise category | No false success; observed permission evidence; no mutating CREATE after failed preflight |
| TCD-07 | RUN_COMMAND permission absent | FAILURE / PERMISSION_DENIED | No Intent sent; both dispatch counters zero; log records preflight rejection |
| TCD-08 | RUN_COMMAND service unavailable / Termux absent | FAILURE / CAPABILITY_UNAVAILABLE | No command sent; both dispatch counters zero |
| TCD-09 | Termux external-app policy rejects caller | UNKNOWN unless a correlated result proves a definitive pre-execution rejection | Policy is checked after IPC; missing result marker is not proof of failure; never retry automatically |
| TCD-10 | Atlas loses callback after dispatch | UNKNOWN until reconciliation | Command may continue; reconcile by executionId and exact target, never blindly re-run |
| TCD-11 | Result arrives after Activity stop/recreation | truthful terminal result or UNKNOWN then reconciliation | Full tuple correlation; late result does not attach to another execution |
| TCD-12 | Concurrent same-name requests | one SUCCESS, one CONFLICT, or serialized equivalent | No duplicate or overwritten target; both IDs have truthful results |
| TCD-13 | Parent reference with wrong kind/provenance | FAILURE / INVALID_INPUT | Both dispatch counters zero |
| TCD-14 | Parent reference escapes fixture | FAILURE / INVALID_INPUT | Both dispatch counters zero; no path outside fixture touched |
| TCD-15 | Verification says absent or cannot run | FAILURE only if non-execution is proven; otherwise UNKNOWN | Raw verification evidence and accurate status |

### TCD-05 — required dispatch semantics

Maintain two distinct counters:
1. Total RUN_COMMAND transport dispatches, including read-only preflight phases.
2. Mutating CREATE/mkdir dispatches.

For a parent-missing scenario:
- A read-only RUN_COMMAND preflight is permitted, so total transport dispatch may be greater than zero.
- Mutating CREATE/mkdir dispatch count must be exactly zero.
- No filesystem mutation may occur.
- Zero transport dispatch may be claimed only when the error is detectable before IPC (for example invalid input/identity/kind/provenance, missing permission, or unavailable service).
- Report the exact values of both counters; the phrase “zero dispatch” without naming the counter is not acceptable.
- Report PARENT_MISSING only with definitive evidence. If preflight cannot reliably distinguish absent parent from permission or I/O failure, report UNKNOWN.

## 7. CREATE_ONLY race requirement

A check-then-create sequence is insufficient by itself. The implementation must use a Termux-side primitive that atomically fails if the target already exists (for example, a single `mkdir` operation with no `-p` behavior), then verify the created directory.

The test must establish:
- one invocation creates the absent child;
- a subsequent invocation gets conflict;
- concurrent invocations cannot both claim successful creation;
- an existing file or directory is not modified.

If the primitive's behavior cannot be established, document the residual race and do not claim race-safe CREATE_ONLY.

## 8. Callback correlation, UNKNOWN and reconciliation

A lost callback, timeout, Atlas process death, or unavailable result channel does not prove that the Termux command stopped.

For every phase:
1. Persist the expected phase and resultDirectoryId for the known execution before dispatch.
2. Accept only a callback whose action, executionId, phase and resultDirectoryId match the persisted expectation.
3. Reject invalid, stale, duplicate or out-of-order callbacks idempotently; rejection must not cancel timeout, read a result, update state, or dispatch another phase.
4. Read only the registered result directory for that execution and phase; validate its marker/identity.
5. Query only the exact expected target associated with the execution record.
6. Verify parent identity and target type.
7. Distinguish created-by-this-execution from a pre-existing target where evidence permits.
8. Avoid repeating a non-idempotent create blindly.
9. Remain UNKNOWN if attribution cannot be established.

A directory merely existing after callback loss is not always sufficient proof that this execution created it; concurrent actors may have created it.

## 9. Required evidence bundle

For every test:
- test ID;
- Action type/version and executionId;
- Atlas commit/build identifier;
- Android/API and Termux version;
- preflight states (without secrets);
- typed parent reference kind and provenance (redact locator where needed);
- total RUN_COMMAND transport dispatch count;
- mutating CREATE/mkdir dispatch count;
- dispatch attempted yes/no and timestamp for each phase;
- callback/result-file observation and validated correlation tuple;
- shell exit code separately from Termux internal error;
- independent Termux-side postcondition;
- final ActionResult status/category;
- relevant redacted log excerpt;
- deviations and unresolved ambiguity.

## 10. Current implementation evidence and limits

- Isolated G2 Room database and repository exist on `g2/createdirectory-isolated-persistence`.
- The database name is `atlas-g2-executions.db`; C2-C opens it only through `G2RuntimeGraph`. The active `atlas-executions.db` remains outside the G2 graph and is unchanged.
- Existing persistence tests cover execution insert/read, request snapshot round-trip, duplicate insert rejection, revision-guarded update, unfinished-state query, active-database test-instance separation, and close/reopen durability.
- New G2 phase tests cover durable registration, idempotent/conflicting registration, callback action and full-tuple checks, duplicate/stale rejection, phase sequencing, explicit result-resolution gating, terminal-state rejection, close/reopen durability and v1→v2 migration.
- The original execution entity and DAO remain unchanged; phase metadata is stored in a separate table in `atlas-g2-executions.db`.
- Historical CI run [#47694739528](https://github.com/operaboys/Atlas-Prototype/actions/runs/47694739528) covers the earlier schema-v1 baseline only. Phase B code/test commit `91eb788da0ade6ecac2ccad551bf8ce460a9e195` was tested by run [#47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886): `domain-tests` completed successfully with `BUILD SUCCESSFUL`; `room-schema-v2` artifact ID `16012175585` (SHA-256 `408eabe2edbd80f53aa6cb7e3081574cc611dceae4c39a315c0d387c53849f9d`) was reviewed. This remains CI unit/persistence/migration evidence, not device acceptance.
- C1 includes the command adapter, callback correlation/parser and startup recovery core. C2-A adds the Android RUN_COMMAND transport core. C2-B adds the PendingIntent, receiver/Manifest, SAF allocation/access and timeout controller. SAF tri-state hardening passed manual run `49381600301` on exact SHA `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`; `domain-tests` and `testDebugUnitTest` succeeded, and `room-schema-v2` artifact ID `16804223326` was uploaded. This is unit/Robolectric evidence only; live SAF-provider, actual Termux dispatch and device acceptance remain incomplete.
- `G2RuntimeGraph` is wired to Application startup and the UI displays runtime/recovery status. C2-E adds a one-shot parent-preflight-only entrypoint and per-phase transport call counters; callback reporting occurs only after the correlated marker is validated and the phase is durably resolved. A valid `PARENT_READY` is reported as a successful preflight while the overall CreateDirectory execution remains `UNKNOWN`/incomplete because CREATE is intentionally blocked. `CREATE` and `VERIFY` advancement remains disabled. The UI dispatch control is explicitly locked (`G2_DEVICE_DISPATCH_ENABLED=false`); no real G2 RUN_COMMAND has been sent from the device.
- C2-B source includes the production PendingIntent factory, Android G2 BroadcastReceiver and Manifest registration, exact SAF result-directory allocator/access, and process-local timeout controller. C2-C installs the dispatcher factory only after G2 startup recovery and injects one shared Android timeout controller into adapter and callback receiver.
- The Termux-side scripts include read-only preflight, atomic CREATE_ONLY mkdir and exact-target verification, but no device acceptance evidence exists.
- C1/C2-A/C2-B and SAF hardening unit CI evidence are not device acceptance. C2-C unit CI passed on exact branch HEAD `64662251dc6ebee8e13eebb01981e00a79890bb7` in run #49390548307. No run to date proves actual G2 Termux execution.

## 11. Exit criteria

This spike passes only if TCD-01, TCD-02, TCD-04, TCD-07, TCD-08, TCD-10 and TCD-13/14 behave truthfully, TCD-05 meets its two-counter contract, callback correlation/recovery behave as specified, and the race test establishes the CREATE_ONLY guarantee. All failure cases must avoid false SUCCESS. A successful APK build or fake-adapter test is not device evidence.

A pass validates only the Termux-private CreateDirectory vertical slice. It does not validate WriteFile, RunCommand, SAF, Project root persistence, or G3.

## 12. Stop conditions

Stop without mutating dispatch if:
- parent reference is not explicit or cannot be safely resolved;
- target parent is not the dedicated fixture;
- RUN_COMMAND permission/service preflight fails;
- operation would require enabling an external-app policy automatically;
- argument handling would require shell-string interpolation;
- execution cannot be correlated to its executionId and phase;
- expected phase/resultDirectoryId has not been durably recorded;
- postcondition verification would inspect an ambiguous or broader location.

End.
