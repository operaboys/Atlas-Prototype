# G2 — Async Port and Execution Repository Contract

Status: Interfaces and test fakes implemented; no production persistence or Termux adapter.
Related decision: G2-ADR-001.

## Purpose

Define the boundary needed to submit CreateDirectory to an asynchronous adapter and track its outcome without confusing dispatch acceptance with completion.

## Implemented contracts

### AsyncDirectoryCreationPort

- Accepts the existing semantic DirectoryCreationRequest and a DirectoryExecutionEventSink.
- Returns a dispatch receipt: Accepted or Rejected.
- Emits later semantic events correlated by the original ExecutionId.
- Contains no Android, Intent, PendingIntent, Termux, shell, or SAF types.

Accepted means only that the adapter accepted responsibility for dispatch. It is not evidence that the operation ran or succeeded.

### DirectoryExecutionRepository

- insertIfAbsent(execution): atomically reserve a unique execution ID.
- get(executionId): retrieve the tracked execution.
- update(execution): update an existing record only.
- getUnfinished(): return PREPARED, DISPATCHED, and UNKNOWN records for reconciliation.

The interface requires atomic insert-if-absent semantics from any production implementation. The in-memory test fake is single-process and is not proof of durable or cross-process atomicity.

## Fake coverage

- Accepted dispatch does not itself emit or imply completion.
- Fake adapter can emit semantic events with the same execution ID.
- Rejected dispatch does not imply command execution.
- Repository insert/read/update behavior.
- Duplicate execution ID cannot overwrite the original record in the fake.
- Unfinished query includes PREPARED, DISPATCHED, UNKNOWN, excludes terminal states.

## Important ordering invariant for production coordinator

1. Validate the semantic request.
2. Create execution ID.
3. Persist PREPARED record successfully.
4. Only then call adapter dispatch.
5. If adapter returns Accepted, transition to DISPATCHED unless a correlated completion event has already been buffered.
6. If adapter returns Rejected and rejection is proven pre-dispatch, transition to FAILED.
7. If dispatch throws or transport outcome is ambiguous, transition to UNKNOWN.
8. Every event is correlated by execution ID and reduced against the stored state.
9. Duplicate events must be idempotent.
10. Never blindly retry an UNKNOWN CREATE_ONLY request.

The callback/event sink may be invoked very quickly, including before dispatch returns. A production coordinator must buffer or serialize events so a verified completion cannot be lost or overwritten by a later DISPATCHED update. The current test fake demonstrates event shape only; it does not yet implement this coordinator.

## Not implemented

- Durable database-backed repository.
- Transactional event/state updates.
- Coordinator that enforces persist-before-dispatch.
- Process-death recovery and startup reconciliation.
- Production async Termux adapter.
- Termux-side atomic create and verification.
- UI integration.

## Next implementation order

1. Add coordinator with persist-before-dispatch and early-event buffering.
2. Test callback-before-receipt, duplicate callbacks, late callback, thrown dispatch, and process restart semantics using fakes.
3. Select a durable storage implementation and schema; persist enough request identity to reconcile the exact target safely without storing secrets.
4. Only after those tests pass, implement Termux RUN_COMMAND adapter and device validation.

No APK installation or device-side operation is required for this stage.
