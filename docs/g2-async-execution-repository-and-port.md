# G2 — Async Port and Execution Repository Contract

Status: Coordinator concurrency hardening and request snapshot implemented; durable repository and Termux adapter not implemented.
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

## Required durable storage design
The first durable implementation should use a transactional local database (Room/SQLite is the current candidate; no dependency or schema has been committed yet). The table should be versioned and include at least:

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

Requirements:
1. Insert PREPARED in a committed transaction before dispatch.
2. Update state with a conditional revision/status check so stale callbacks cannot overwrite newer state.
3. Keep each execution row independently addressable by execution ID.
4. On startup, enumerate PREPARED, DISPATCHED, UNKNOWN. Do not automatically dispatch them again.
5. PREPARED after process death is ambiguous: the crash may have happened before or after the adapter call. Reconcile first.
6. DISPATCHED/UNKNOWN require adapter-specific evidence. If evidence cannot establish whether this execution created the target, retain UNKNOWN.
7. Never infer success from mere existence when another actor could have created the same name.
8. Retain terminal rows for audit/reconciliation policy; deletion/expiry policy must be decided separately.
9. Do not persist secrets, raw shell strings, or transient Android callback objects.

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
- Schema version 1 Room/SQLite database, execution entity, DAO, and repository are now implemented.
- Repository updates are guarded by the record revision inside a database transaction; successful updates increment the revision.
- Robolectric tests cover round-trip serialization, duplicate IDs, stale writers, unfinished-state enumeration, and close/reopen persistence.
- Migration from schema version 1 onward is not implemented yet; future schema changes must add explicit Room migrations and commit exported schema JSON.
- Startup reconciliation policy and resource-reference resolver.
- Production asynchronous Termux adapter.
- Termux-side atomic create and exact-target verification.
- UI integration.

## Next order
1. Run CI for the Room-backed repository and persistence tests.
2. Inspect and commit the generated Room schema JSON for version 1.
3. Add migration tests whenever the schema changes.
4. Integrate the durable repository with app lifecycle/startup reconciliation.
5. Only then implement the Termux RUN_COMMAND adapter and device validation.

No APK installation or device-side operation is required for the current stage.