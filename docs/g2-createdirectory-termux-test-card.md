# G2 Test Card — Termux Private Filesystem CreateDirectory

Status: READY FOR CONTROLLED DEVICE EXECUTION after adapter implementation
Decision: G2-ADR-001
Target: disposable directory under Termux private home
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
- Termux version;
- Termux RUN_COMMAND service resolution result;
- Atlas `com.termux.permission.RUN_COMMAND` grant state;
- Termux external-app allowance state (observe only; do not modify automatically);
- exact disposable parent path;
- parent exists and is a directory;
- parent is writable by Termux;
- no child with the test target name exists for the success case.

If any precondition fails, stop before dispatch and record the specific reason.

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
- Termux adapter checks service, permission, package visibility and explicit parent reference.
- Adapter sends a fixed operation through RUN_COMMAND using safely separated arguments; no interpolation of user-controlled data into shell code.
- A unique executionId correlates dispatch and result.
- Adapter verifies the postcondition in Termux's authoritative filesystem namespace.
- SUCCESS only after verification confirms the child is a directory under the intended parent.
- Existing target maps to CONFLICT; no overwrite or reuse.
- If command may have run but result/verification is unavailable, return UNKNOWN.
- A missing callback alone is not proof of failure.

## 6. Test cases

| ID | Scenario | Expected Action outcome | Required evidence |
|---|---|---|---|
| TCD-01 | New absent child | SUCCESS | Termux-side `test -d` or equivalent confirms exact child; independent check after Action |
| TCD-02 | Same child repeated | FAILURE / CONFLICT | Existing directory remains unchanged; second call does not report success |
| TCD-03 | Existing regular file at target | FAILURE / CONFLICT | File remains a file; contents/hash unchanged |
| TCD-04 | Invalid names: empty, `.`, `..`, slash, backslash, control chars | FAILURE / INVALID_INPUT | Adapter dispatch count zero; no filesystem mutation |
| TCD-05 | Parent missing | FAILURE / precondition | No child created; dispatch zero if resolver detects it before dispatch |
| TCD-06 | Parent not writable / permission denied | FAILURE / PERMISSION_DENIED or FILESYSTEM_FAILURE with precise category | No false success; observed permission evidence |
| TCD-07 | RUN_COMMAND permission absent | FAILURE / PERMISSION_DENIED | No Intent sent; log records preflight rejection |
| TCD-08 | RUN_COMMAND service unavailable / Termux absent | FAILURE / CAPABILITY_UNAVAILABLE | No command sent |
| TCD-09 | Termux external-app policy rejects caller | FAILURE / ADAPTER_REJECTED or permission category, based on observed platform result | Exact exception/result stage; no claim of execution |
| TCD-10 | Atlas loses callback after dispatch | UNKNOWN until reconciliation | Command may continue; reconcile by executionId and exact target, never blindly re-run |
| TCD-11 | Result arrives after Activity stop/recreation | truthful terminal result or UNKNOWN then reconciliation | ExecutionId correlation; late result does not attach to another execution |
| TCD-12 | Concurrent same-name requests | one SUCCESS, one CONFLICT, or serialized equivalent | No duplicate or overwritten target; both IDs have truthful results |
| TCD-13 | Parent reference with wrong kind/provenance | FAILURE / INVALID_INPUT | Adapter dispatch zero |
| TCD-14 | Parent reference escapes fixture | FAILURE / INVALID_INPUT | No command sent; no path outside fixture touched |
| TCD-15 | Verification says absent or cannot run | FAILURE only if non-execution is proven; otherwise UNKNOWN | Raw verification evidence and accurate status |

## 7. CREATE_ONLY race requirement

A check-then-create sequence is insufficient by itself. The implementation must use a Termux-side primitive that atomically fails if the target already exists (for example, a single `mkdir` operation with no `-p` behavior), then verify the created directory.

The test must establish:
- one invocation creates the absent child;
- a subsequent invocation gets conflict;
- concurrent invocations cannot both claim successful creation;
- an existing file or directory is not modified.

If the primitive's behavior cannot be established, document the residual race and do not claim race-safe CREATE_ONLY.

## 8. UNKNOWN and reconciliation

A lost callback, timeout, Atlas process death, or unavailable result channel does not prove that the Termux command stopped.

Reconciliation must:
1. query only the exact expected target associated with the execution record;
2. verify parent identity and target type;
3. distinguish created-by-this-execution from pre-existing target where evidence permits;
4. avoid repeating a non-idempotent create blindly;
5. remain UNKNOWN if attribution cannot be established.

A directory merely existing after a lost callback is not always sufficient proof that this execution created it; concurrent actors may have created it.

## 9. Required evidence bundle

For every test:
- test ID;
- Action type/version and executionId;
- Atlas commit/build identifier;
- Android/API and Termux version;
- preflight states (without secrets);
- typed parent reference kind and provenance (redact locator where needed);
- dispatch attempted yes/no and timestamp;
- callback/result-file observation;
- shell exit code separately from Termux internal error;
- independent Termux-side postcondition;
- final ActionResult status/category;
- relevant redacted log excerpt;
- deviations and unresolved ambiguity.

## 10. Exit criteria

This spike passes only if TCD-01, TCD-02, TCD-04, TCD-07, TCD-08, TCD-10 and TCD-13/14 behave truthfully, and the race test establishes the CREATE_ONLY guarantee. All failure cases must avoid false SUCCESS. A successful APK build or fake-adapter test is not device evidence.

A pass validates only the Termux-private CreateDirectory vertical slice. It does not validate WriteFile, RunCommand, SAF, Project root persistence, or G3.

## 11. Stop conditions

Stop without dispatch if:
- parent reference is not explicit or cannot be safely resolved;
- target parent is not the dedicated fixture;
- RUN_COMMAND permission/service preflight fails;
- operation would require enabling an external-app policy automatically;
- argument handling would require shell-string interpolation;
- execution cannot be correlated to its executionId;
- postcondition verification would inspect an ambiguous or broader location.

End.


## 12. Current prototype UI execution procedure

The feature branch adds a real adapter section to MainActivity while preserving the Fake Adapter demo.

Before the first real run:
1. In Termux, manually create the exact disposable parent `/data/data/com.termux/files/home/atlas-g2-createdirectory-fixture` only after confirming it does not already exist.
2. Ensure Atlas has the existing persisted `Documents/AtlasResults` SAF result folder. If not, use the Experiment 5 folder picker and select that folder.
3. In Atlas, tap **Select approved G2 fixture**. This records explicit parent-context selection in the prototype UI.
4. Enter a unique child name and tap **Run CreateDirectory (Termux)**.
5. Record the execution ID and use **Refresh real execution status** to inspect the durable Room status. The latest G2 execution ID is retained across Activity/process recreation so the status can be refreshed after reopening Atlas.
6. Independently inspect only that exact child from Termux and record the observed filesystem type.

The app does not create or clean up the fixture parent. Do not run a second success case with the same name; it should be used as the conflict case. Do not remove the test data until evidence is captured and cleanup is separately reviewed.

End.
