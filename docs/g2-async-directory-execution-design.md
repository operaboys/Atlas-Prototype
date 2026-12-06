# G2 — Asynchronous Directory Execution Design

Status: Domain execution model, coordinator and isolated G2 persistence are implemented. The G2-only database now has a phase-intent table, schema version 2 migration, atomic intent registration, expected-action/full-tuple callback acceptance, duplicate rejection and an explicit phase-result resolution gate. New persistence and migration tests passed manual workflow run [47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886) on branch head `0803d6513c8ce8989553c30448570a9d5d01de2e`; generated Room schema artifact `room-schema-v2` (ID `16012175585`) was reviewed and committed at `dc2ee9c4e658c119e4d2156b3f9649739f2317d2`. The G2 workflow supports `workflow_dispatch` and a path-filtered `push` on `main`; this run used `workflow_dispatch`. The workflow exports the generated Room schema as `room-schema-v2`. Trigger configuration was not changed in this Phase B work. Termux adapter, receiver integration, exact-target verification, G2 startup recovery, UI integration and device acceptance remain unimplemented.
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

## 9. Not implemented

- G2 Android RUN_COMMAND service adapter.
- G2 PendingIntent callback receiver integration.
- Termux-side exact-target verifier and atomic mkdir execution.
- G2 startup/process-death recovery using only the isolated G2 store.
- UI states for pending/unknown/reconciled G2 outcomes.
- Device evidence required by the Termux Test Card.

## 10. Next sequence — design/implementation gates

1. Define the isolated G2 schema/repository extension for phase intent, expected phase and resultDirectoryId; preserve the active database untouched. — IMPLEMENTED in schema v2; CI PASS in run #47707111886.
2. Add persistence and revision/idempotency tests for phase registration and callback acceptance/rejection. — IMPLEMENTED; CI PASS in run #47707111886.
3. Define startup reconciliation rules over known G2 execution IDs and exact phase result directories; no redispatch, broad scan or cleanup.
4. Implement the fixed-operation Termux adapter only after the phase metadata and callback contracts are implemented and reviewed.
5. Integrate receiver/result parsing and exact-target verification with full tuple validation.
6. Obtain a separate safety approval before any Application/bootstrap/UI/Manifest wiring or device-side dispatch.
7. Execute the Test Card only after all preceding gates pass.

No automatic retry is introduced. No active database, bootstrap, schema, migration, user data, Logger/Journal or device state is in scope for the current stage.

End.
