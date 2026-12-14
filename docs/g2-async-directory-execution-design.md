# G2 — Asynchronous Directory Execution Design

Current exact-HEAD SAF hardening CI: PASS — manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301), event `workflow_dispatch`, branch `g2/createdirectory-isolated-persistence`, SHA `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`, job `domain-tests`. The log shows `kspDebugKotlin`, production Kotlin/Java compilation, `kspDebugUnitTestKotlin`, `compileDebugUnitTestKotlin`, and `testDebugUnitTest` completed with `BUILD SUCCESSFUL`. Artifact `room-schema-v2` ID `16804223326`, SHA-256 `2f87d1ef8da50174a93b3d8ab3928ebe812220ee512e17675c41448e50779f5a`. This is unit-CI only; no live SAF provider, real Termux RUN_COMMAND dispatch, Application/UI/startup wiring, or device acceptance is established.

Status: Domain execution model, G2-only persistence, C1 callback/parser/recovery cores, C1 command adapter, C2-A Android transport and C2-B Android callback/SAF/timeout source are implemented. The pre-hardening C2-B baseline passed the existing manual G2 Domain Tests run [49369193281](https://github.com/operaboys/Atlas-Prototype/actions/runs/49369193281) on exact branch HEAD `e7a3979426f3182cf4a4ec8a59189b59f7874792` (event `workflow_dispatch`, job `domain-tests`, `BUILD SUCCESSFUL`). Artifact `room-schema-v2` ID `16797798148`, digest `sha256:65e7bf44eceb3fad4e5708284b13815bb58ecc5c347028c7d801cbd14109c848` was uploaded. This is unit-CI evidence only; it does not prove Application/UI/startup wiring, actual Termux RUN_COMMAND dispatch, or device acceptance. The adapter timeout-arm hook still requires Android controller injection in C2-C; the isolated default remains no-op. No Application/UI/startup wiring or actual Termux dispatch exists. C2-C Application startup/UI wiring and device acceptance remain separate gates.
SAF hardening CI evidence (2026-12-14): manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact branch HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5` (event `workflow_dispatch`, job `domain-tests`, attempt 1) completed successfully. Logs confirm KSP, Kotlin/Java main and unit-test compilation, and `testDebugUnitTest` all completed; Gradle reported `BUILD SUCCESSFUL` (25 actionable tasks). Artifact `room-schema-v2` ID `16804223326`, size 4,965 bytes, SHA-256 `2f87d1ef8da50174a93b3d8ab3928ebe812220ee512e17675c41448e50779f5a` was uploaded. This validates the SAF hardening unit/Robolectric test suite on this exact SHA; it is not live SAF-provider or device acceptance and does not prove real Termux RUN_COMMAND dispatch, Application/UI/startup wiring, or C2-C integration.

Current SAF hardening follow-up (2026-12-14): commits `3b0f733f88bebb680cb73d777c7ddcc372768d61` and `15a88cf62fb646b354761db3cedf74e89a84b4a7` add tri-state exact-document lookup. The selected parent must first be confirmed as an existing directory; the exact target is created only after its query returns the explicit `FileNotFoundException` not-found signal (`DEFINITIVELY_MISSING`). Null cursor, empty/malformed/multi-row cursor, and provider/security errors are `UNKNOWN` and must not create anything. Source commit: `3b0f733f88bebb680cb73d777c7ddcc372768d61`; test commit: `15a88cf62fb646b354761db3cedf74e89a84b4a7`. The current branch tip contains these source/test commits; CI for this follow-up passed in manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`; see current evidence below. Earlier run #49369193281 validates pre-hardening SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792` only. These are Robolectric/unit tests with injected SAF operations, not live-provider or device acceptance. Application wiring and actual Termux dispatch remain out of scope.

Related: G2-ADR-001; G2 Test Card — Termux Private Filesystem CreateDirectory.

## 1. Problem

The current `DirectoryCreationPort.create()` is synchronous and returns a terminal outcome. Termux RUN_COMMAND crosses an external service/process boundary: accepting a service request is not proof that the shell operation completed, and callback/result delivery can be lost independently of execution.

Calling the synchronous port and waiting for a callback would block the caller or encourage an unsafe timeout-to-failure conversion. Neither is acceptable.

## 2. Design boundary

Keep the semantic Action and domain contract independent of Android and Termux APIs.

The asynchronous boundary is modeled as execution state plus correlated events:
- `DirectoryExecution`
- `DirectoryExecutionStatus`
- `DirectoryExecutionEvent`
- `DirectoryExecutionReducer`

No Android Intent, PendingIntent, Service, SAF URI, Termux class, shell command, coroutine, or UI type appears in this domain contract.

The current synchronous `DirectoryCreationPort` remains in place for the existing Fake Adapter demo. It is not silently reinterpreted as the Termux async contract.

## 3. State model

`PREPARED`
- A validated request has an execution ID.
- No external dispatch has been accepted.
- A dispatch rejection can become FAILED without implying command execution.

`DISPATCHED`
- The external execution boundary accepted the request.
- This is not SUCCESS and must not display “directory created”.

`UNKNOWN`
- The operation may have run, but available evidence cannot establish its outcome.
- Examples: callback lost, timeout after accepted dispatch, process interruption, result channel unavailable.
- UNKNOWN may later be reconciled by authoritative evidence correlated to the same execution ID.

`SUCCEEDED`
- A trusted completion verifier confirmed that the exact child is a directory under the intended parent.
- A callback alone or exit code alone is insufficient unless the adapter's verification contract makes it authoritative.

`FAILED`
- A reliable rejection before dispatch, or a confirmed execution/verification failure.
- Do not use FAILED when execution may have succeeded but evidence is missing.

## 4. Allowed transitions

| Current | Event | Next | Meaning |
|---|---|---|---|
| PREPARED | DispatchAccepted | DISPATCHED | Transport accepted; no success claim |
| PREPARED | DispatchRejected | FAILED | Proven not dispatched |
| PREPARED / DISPATCHED | OutcomeUncertain | UNKNOWN | Cannot establish outcome |
| DISPATCHED / UNKNOWN | CompletionVerified | SUCCEEDED | Authoritative postcondition |
| DISPATCHED / UNKNOWN | CompletionFailed | FAILED | Reliable failure evidence |
| any state | event for another execution ID | unchanged | Correlation guard |
| terminal state | late uncertainty/duplicate event | unchanged | Terminal result protected |

A terminal state is not overwritten by late duplicate or contradictory transport notifications. If later authoritative evidence conflicts with a terminal result, record an integrity/reconciliation incident rather than silently rewriting history.

## 5. Execution identity, phase correlation and persistence contract

The execution ID is created before dispatch and included in:
- the durable Atlas execution record;
- adapter request metadata;
- callback/result correlation;
- verification/reconciliation lookup.

Do not use Activity instance identity as execution identity. Activity recreation, navigation, or process lifecycle must not cause a result to attach to another operation.

The accepted phase-correlation contract is:
- Each RUN_COMMAND phase has a unique tuple `(executionId, phase, resultDirectoryId)`.
- The expected phase and resultDirectoryId are durably persisted before that phase crosses the IPC boundary.
- Receiver validates action, all tuple fields, and the persisted expected phase before cancelling timeout, reading result, changing projection, or dispatching the next phase.
- Invalid, stale, duplicate and out-of-order callbacks are idempotently rejected and cannot mutate timeout/state/phase progression.
- Result content is read only from the registered result directory for that execution and phase, with marker/identity validation.

### Current persistence implementation

The isolated G2 branch adds:
- `AtlasG2ExecutionDatabase`, database name `atlas-g2-executions.db`;
- `RoomG2DirectoryExecutionRepository`;
- Room schema version 2, with a new G2-only phase-intent table and an explicit 1→2 migration;
- a phase-intent API that records `(executionId, phase, resultDirectoryId, expectedAction)` before dispatch, rejects conflicting/repeated registrations, and permits only one unresolved phase at a time;
- atomic callback acceptance against the latest persisted phase, result-directory ID and expected action; duplicate and out-of-order callbacks are rejected;
- a separate phase-resolution marker so callback receipt alone cannot authorize the next phase;
- Robolectric coverage for registration, tuple/action mismatch, duplicate and stale callbacks, phase sequencing, terminal executions, close/reopen durability and v1→v2 migration.

The G2 database class explicitly documents that the application does not open it in this stage. The existing execution entity and DAO are unchanged; phase metadata lives in a separate G2-only table. The active `AtlasExecutionDatabase` remains version 1 and is not part of this migration. These APIs are persistence primitives only: no Android receiver calls them yet, and no transport dispatch is wired.

The G2 store must remain isolated. Do not route G2 records through `atlas-executions.db`, the active application repository, or Logger/Journal persistence.

## 6. Verification and CREATE_ONLY

The adapter must not report CompletionVerified merely because:
- startService/startForegroundService returned;
- Termux accepted the request;
- a PendingIntent callback arrived;
- shell exit code is zero without checking the intended postcondition;
- a directory with the name exists but cannot be attributed to this execution when attribution matters.

For CREATE_ONLY, the Termux-side operation should use a single atomic create primitive (e.g. `mkdir` without `-p`) and classify an existing target as Conflict. Then verify the exact target type and parent.

If the callback is lost, reconciliation may verify the target. If another actor could have created it, mere existence may not prove this execution created it; keep UNKNOWN unless the evidence distinguishes the cases.

## 7. Error taxonomy

- RejectedBeforeDispatch: reliable evidence the command was not sent/accepted.
- PermissionDenied / CapabilityUnavailable: preflight failures before dispatch.
- Conflict: atomic create reports target already exists.
- Failed: execution or verification failure is established.
- Unknown: dispatch may have happened but completion cannot be established.

Transport-specific exceptions and Termux internal error codes must be mapped in infrastructure. Domain receives semantic events only.

For the Android transport, local preflight rejection occurs before durable phase intent and before IPC. Once `startService` is attempted, a null return or exception is conservatively `UNKNOWN`; a non-null return means Android accepted the service start, not that the shell command ran. Termux's `allow-external-apps` check occurs after IPC and is not preflight-readable by Atlas. Termux's Storage permission for the external result directory is also a manual device prerequisite, not inferred from Atlas's own permission grant.

## 8. Implemented and tested

- Pure domain execution state and event model.
- Correlation by ExecutionId at the domain reducer level.
- Guard against events for another execution.
- Dispatch acceptance is not success.
- UNKNOWN state and reconciliation transition from UNKNOWN to verified success/failure at the domain-model level.
- Terminal-state protection.
- Asynchronous adapter interface and coordinator.
- Request snapshot retained with each prepared execution.
- Coordinator invokes external adapter outside its lock and buffers callback races.
- Repository update failures are surfaced rather than silently ignored.
- Isolated G2 Room database and repository, with the persistence tests listed above.

Historical baseline evidence only: manual GitHub Actions run [#47694739528](https://github.com/operaboys/Atlas-Prototype/actions/runs/47694739528) passed `testDebugUnitTest` on code commit `a558b711efbcdf56956b038e03788e8c95a7cfe8`; it predates the phase-intent implementation. The current implementation commit `91eb788da0ade6ecac2ccad551bf8ce460a9e195` was validated by run [#47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886) on branch head `0803d6513c8ce8989553c30448570a9d5d01de2e`; `domain-tests` and the schema upload completed successfully. The generated G2 schema v2 was committed at `dc2ee9c4e658c119e4d2156b3f9649739f2317d2`. This remains unit/persistence and migration evidence only, not device evidence.

## 9. Remaining implementation gates

- C2-A Android RUN_COMMAND transport and the pre-hardening C2-B baseline passed manual unit CI. Run `49369193281` validates exact SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792`; SAF hardening commits `3b0f733` and `15a88cf` are not covered by that run. No Application/UI/startup wiring or actual Termux dispatch exists.
- The pre-hardening C2-B implementation baseline and unit CI are complete on exact SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792`; current SAF hardening passed exact-HEAD manual unit CI in run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`; device acceptance remains open. The legacy receiver remains unchanged.
- C2-B includes exact SAF per-phase result-directory allocation/marker reads and the Android process-local timeout controller. The adapter exposes the timeout-arm hook after durable intent and before IPC; C2-C must inject the Android controller (the isolated default remains no-op).
- C2-C startup wiring for the G2-only database and recovery coordinator; no active database or legacy bootstrap changes.
- C2-C UI state wiring for pending, unknown and reconciled G2 outcomes.
- Device evidence required by the Termux Test Card.

## 10. Next sequence — implementation gates

1. Run `49369193281` validates only the pre-hardening C2-B baseline on exact SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792`; current branch tip containing source commit `3b0f733` and test commit `15a88cf` still requires exact-SHA CI.
2. The pre-hardening C2-B baseline source and unit CI are complete; the SAF hardening follow-up is not yet CI-validated. Keep the legacy receiver unchanged. C2-C remains a separate gate.
3. Implement C2-C only after B passes; wire the G2-only store/recovery and UI without opening or modifying the active database.
4. Execute the Test Card only after all integration gates pass and the device-side safety gate is separately approved.

No automatic retry is introduced. No active database, bootstrap, schema, migration, user data, Logger/Journal, Termux settings or device state is in scope for C2-B.
End.
