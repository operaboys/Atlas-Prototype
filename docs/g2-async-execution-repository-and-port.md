# G2 — Async Port and Execution Repository Contract

Status: Domain coordinator and G2-only Room execution repository are implemented. Phase-level durable intent, expected action/resultDirectoryId, persistence-level callback correlation and phase-result gating are implemented in schema v2; unit/persistence and migration tests passed manual workflow run [47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886) on branch head `0803d6513c8ce8989553c30448570a9d5d01de2e`. Generated schema artifact `room-schema-v2` (ID `16012175585`) was reviewed and committed at `dc2ee9c4e658c119e4d2156b3f9649739f2317d2. Android receiver integration, startup recovery and Termux adapter remain unimplemented.
Related decision: G2-ADR-001.

## Implemented contracts

### AsyncDirectoryCreationPort
- Accepts semantic DirectoryCreationRequest and DirectoryExecutionEventSink.
- Returns Accepted or Rejected.
- Emits later semantic events correlated by ExecutionId.
- Contains no Android, Intent, PendingIntent, Termux, shell, or SAF types.
- Coordinator calls adapter code outside its own lock.

Accepted means only that the adapter accepted responsibility for dispatch. It is not evidence that the operation ran or succeeded.

### DirectoryExecutionRepository
- insertIfAbsent(execution): atomically reserve a unique execution ID.
- get(executionId): retrieve the tracked execution.
- update(execution): update an existing record only.
- getUnfinished(): return PREPARED, DISPATCHED, and UNKNOWN records.

The interface requires atomic insert-if-absent semantics from any production implementation. The in-memory test fake is single-process and is not proof of durable or cross-process atomicity.

### Execution request snapshot
DirectoryExecutionRequestSnapshot captures the immutable semantic identity required for reconciliation:
- parent reference ID;
- parent resource kind;
- parent selection provenance;
- one child directory name;
- conflict policy.

It deliberately does not store resolved shell commands, credentials, callback tokens, or platform Intent objects. The reference ID must resolve through the relevant resource registry; a snapshot is not proof that the parent still exists or is accessible.

## Coordinator behavior now implemented
- Validates before dispatch and does not persist invalid input.
- Persists PREPARED plus request snapshot before dispatch.
- Calls external adapter code without holding the coordinator lock.
- Buffers correlated callbacks racing with the dispatch receipt.
- Applies DISPATCHED only after Accepted, then replays buffered events.
- Maps a thrown/ambiguous dispatch to UNKNOWN.
- Treats Rejected with contradictory early callback evidence as UNKNOWN.
- Correlates events by ExecutionId.
- Throws if repository update rejects a state transition; it does not silently report an unpersisted transition as applied.
- Does not retry UNKNOWN.

The coordinator lock only serializes in-process state changes. It is not a cross-process transaction guarantee. A process crash can occur between any two durable writes or between PREPARED persistence and external dispatch.

## Implemented G2 durable persistence
The G2 branch uses `atlas-g2-executions.db`, owned only by `AtlasG2ExecutionDatabase`. Schema version 1 stored the existing execution record. Schema version 2 adds a separate `g2_directory_execution_phases` table through an explicit 1→2 migration; the existing execution entity/DAO and active `AtlasExecutionDatabase` remain unchanged.

The phase table stores execution ID, opaque phase key, sequence, resultDirectoryId, expected callback action, intent timestamp, callback-accepted timestamp and phase-result-resolved timestamp. It contains no shell command, credentials, callback token or Android Intent object.

The G2 repository exposes these persistence rules:

| Field | Purpose |
|---|---|
| execution_id (primary key) | Stable correlation key |
| action_type, action_version | Interpret the stored operation contract |
| status | PREPARED / DISPATCHED / SUCCEEDED / FAILED / UNKNOWN |
| parent_reference_id | Resolve the selected parent resource |
| parent_kind | Avoid confusing Termux paths with SAF/document resources |
| parent_provenance | Preserve explicit-selection requirement |
| directory_name | Exact single child name |
| conflict_policy | CREATE_ONLY |
| created_location_reference, created_location_kind | Verified result, nullable |
| error_category, error_source, error_details | Semantic failure/reconciliation evidence |
| created_at, updated_at | Ordering and stale-record detection |
| revision | Optimistic concurrency / stale update guard |

1. The execution row is inserted before dispatch; phase intent must also be durably committed before its corresponding IPC boundary.
2. Phase registration is atomic and sequence-guarded. Only a new `REGISTERED` result authorizes a future caller to dispatch; `ALREADY_REGISTERED` must not trigger a repeat dispatch.
3. A new phase cannot be registered until the previous phase callback has been accepted and its result explicitly resolved.
4. Callback acceptance requires the latest persisted phase, exact resultDirectoryId and expected action; a callback can be consumed only once.
5. Invalid, stale, out-of-order and duplicate callbacks do not advance state or phase sequence.
6. The persistence API does not itself cancel timeout, read result files, update UI, verify the filesystem or dispatch another phase; those remain receiver/adapter responsibilities.
7. The schema migration changes only the isolated G2 database. The active database is not migrated or opened by this stage.
8. Do not automatically redispatch after restart or when a phase intent already exists.
9. Do not persist secrets, raw shell strings, callback tokens or transient Android callback objects.

## Crash-window analysis
- Crash before PREPARED commit: no durable operation record; adapter must not yet have been called.
- Crash after PREPARED commit but before/during dispatch: dispatch may or may not have happened; mark/recover as UNKNOWN unless adapter evidence proves otherwise.
- Crash after Accepted but before DISPATCHED commit: same ambiguity; do not retry.
- Crash after command execution but before callback/state commit: reconcile exact target with authoritative evidence; otherwise UNKNOWN.
- Crash after SUCCEEDED commit: terminal success can be restored from database.

This design does not promise exactly-once execution. CREATE_ONLY plus reconciliation avoids unsafe blind retries; it cannot manufacture certainty where the external system provides none.

## Tests added in current coordinator hardening
- request snapshot persisted with PREPARED;
- callback from another thread can arrive before receipt without blocking on the dispatch lock;
- repository update failure is surfaced;
- existing callback ordering, duplicate, rejection, exception, and validation cases remain covered.

## Still not implemented
- CI execution and review of the current phase-persistence implementation SHA; the last green run predates schema v2.
- KSP-generated schema-v2 JSON artifact reviewed and committed at `dc2ee9c4e658c119e4d2156b3f9649739f2317d2`; artifact ID `16012175585`, SHA-256 `408eabe2edbd80f53aa6cb7e3081574cc611dceae4c39a315c0d387c53849f9d`.
- Startup reconciliation coordinator and resource-reference resolver.
- Android callback receiver integration with the persistence API.
- Production asynchronous Termux adapter.
- Termux-side atomic create and exact-target verification.
- UI integration and device acceptance.

## Next order
1. Run the G2 Domain Tests workflow on the intended branch/SHA and inspect its job result; Phase B validation completed in run #47707111886 using `workflow_dispatch`.
2. Download/review the generated `room-schema-v2` artifact and commit the exact generated schema JSON; COMPLETED in commit `dc2ee9c4e658c119e4d2156b3f9649739f2317d2`. Do not hand-author its identity hash.
3. Keep this persistence milestone separate from startup recovery, receiver integration and Termux adapter work; each requires its own safety review and approval.
4. Only after those later gates are separately approved should Application/bootstrap/UI/Manifest wiring or device-side dispatch be considered.

No APK installation or device-side operation is required for the current stage.