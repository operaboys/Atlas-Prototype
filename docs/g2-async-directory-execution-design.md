# G2 — Asynchronous Directory Execution Design

Status: Domain state contract implemented; platform adapter and UI integration not implemented.
Related: G2-ADR-001; Termux CreateDirectory Test Card.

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

## 5. Execution correlation and persistence

The execution ID must be created before dispatch and included in:
- the durable Atlas execution record;
- adapter request metadata;
- callback/result correlation;
- verification/reconciliation lookup.

Do not use Activity instance identity as execution identity. Activity recreation, navigation, or process lifecycle must not cause a result to attach to another operation.

The current reducer is pure and in-memory. It does not yet provide durable persistence, WorkManager scheduling, a process-death recovery store, or exactly-once execution. Those are intentionally unimplemented.

Before real device dispatch, the next infrastructure design must specify:
1. durable record creation before external dispatch;
2. idempotent handling of duplicate callbacks;
3. what evidence is retained if Atlas process dies;
4. reconciliation by execution ID and exact target;
5. no blind retry of a possibly completed CREATE_ONLY operation;
6. result retention and privacy boundaries.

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

## 8. Implemented now

- Pure domain execution state and event model.
- Correlation by ExecutionId.
- Guard against events for another execution.
- Dispatch acceptance is not success.
- UNKNOWN state and reconciliation transition from UNKNOWN to verified success/failure.
- Terminal-state protection.
- Unit tests for these reducer behaviors.

## 9. Implemented after initial design

- Asynchronous adapter interface and coordinator.
- Request snapshot retained with each prepared execution.
- Coordinator invokes external adapter outside its lock and buffers callback races.
- Repository update failures are surfaced rather than silently ignored.

## 10. Not implemented yet

- Durable execution repository.
- Android RUN_COMMAND service adapter.
- PendingIntent callback integration for CreateDirectory.
- Termux-side verifier and atomic mkdir operation.
- Process-death reconciliation.
- UI states for pending/unknown/reconciled outcomes.
- Device evidence required by the Termux Test Card.

## 11. Next sequence

1. Run coordinator concurrency and persistence-failure tests in CI.
2. Implement the approved durable execution schema and Room-backed repository.
3. Test process restart and revision-guarded updates.
4. Implement Termux adapter with fixed operation and safely separated arguments.
5. Integrate callback/result files and independent Termux-side verification.
6. Execute the device Test Card.

Do not start step 4 until steps 1–3 pass review.

End.
