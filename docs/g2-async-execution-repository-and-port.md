# G2 — Async Port and Execution Repository Contract

Status: G2 Phase B persistence and C1 core are implemented. C2-A Android RUN_COMMAND transport core and preflight-before-durable-intent ordering passed manual run [49361039969](https://github.com/operaboys/Atlas-Prototype/actions/runs/49361039969) on SHA `3813caa96e722230ca9a31e723b878d0030a233d`, job `domain-tests`, with `BUILD SUCCESSFUL`. Artifact `room-schema-v2` ID `16795412238`, digest `sha256:80b81e35b1c2e9a45d4d5c80091ac3039c59370000c1ceb435d208deeaaefcc2` was uploaded. This is unit-CI evidence only; no actual Termux command was sent. C2-B source is committed through SHA `0f829a1ba9243e9f08463c6a4def8aba1d7170f5`: tuple-specific mutable one-shot PendingIntent factory, isolated Android G2 BroadcastReceiver and Manifest registration, exact SAF phase-directory allocation/marker reads, and process-local timeout controller. The adapter invokes a timeout-arm hook after durable intent and before transport dispatch; C2-C must inject the Android controller (the isolated default remains no-op). C2-B CI is pending; no Application/UI/startup wiring or actual Termux dispatch exists. C2-C startup/UI wiring and device acceptance remain separate gates.
Related decision: G2-ADR-001.

## Implemented contracts

### AsyncDirectoryCreationPort
- Accepts semantic DirectoryCreationRequest and DirectoryExecutionEventSink.
- Returns Accepted or Rejected.
- Emits later semantic events correlated by ExecutionId.
- Contains no Android, Intent, PendingIntent, Termux, shell, or SAF types.
- Coordinator calls adapter code outside its own lock.

Accepted means only that the adapter accepted responsibility for dispatch. It is not evidence that the operation ran or succeeded.

### Termux transport preparation boundary
- `prepare(command)` performs local Android/package/permission/version checks and creates the inert callback resource before a phase intent is durably registered. It must not call `startService` or cross the Termux IPC boundary.
- A preflight rejection occurs before the phase intent is written, so it can truthfully mean zero RUN_COMMAND dispatches.
- After preparation succeeds, the adapter durably records the exact phase intent and only then calls `dispatch(command)`.
- The Android transport targets the explicit `com.termux.app.RunCommandService` component and uses the documented RUN_COMMAND action, argument array, working directory, `app-shell` runner, result directory and PendingIntent extras. The argument vector is capped at 8 KiB; the deprecated background boolean extra is not used.
- A successful Android `startService` return means only that Android accepted the service start. It does not prove Termux ran the command. Any failure after entering `startService` remains `UNKNOWN`; automatic retry is forbidden.
- Preflight verifies Termux package/service resolution, exported service permission contract, Termux version `0.115.0+` for result-directory support, and Atlas's RUN_COMMAND permission grant.
- Termux's `allow-external-apps` property is checked inside Termux after IPC. Atlas cannot reliably preflight it and must never read or modify Termux-private settings automatically.
- The G2 result root is under external shared storage. Termux's own Storage permission is therefore a manual device prerequisite; Atlas cannot infer it from Atlas's permission state and must not change it automatically.
- The production PendingIntent factory, Android BroadcastReceiver, SAF result-directory allocator/access, timeout arming, Application wiring and UI integration are not part of C2-A.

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

## Current validation and remaining gates

- C1 core/domain unit tests passed run [49352259073](https://github.com/operaboys/Atlas-Prototype/actions/runs/49352259073) on SHA `167861992f7ffd5b88d495cfdadb1ce90d660b8b`; this is not Android runtime or device evidence.
- C2-A Android RUN_COMMAND transport source and tests passed the exact manual CI run described above. C2-B source is committed through SHA `0f829a1ba9243e9f08463c6a4def8aba1d7170f5`: tuple-specific mutable one-shot PendingIntent factory, isolated Android G2 BroadcastReceiver and Manifest registration, exact SAF phase-directory allocation/marker reads, and process-local timeout controller. The adapter invokes a timeout-arm hook after durable intent and before transport dispatch; C2-C must inject the Android controller (the isolated default remains no-op). C2-B CI is pending; no Application/UI/startup wiring or actual Termux dispatch exists.
- The existing Manifest already declares `com.termux.permission.RUN_COMMAND` and package visibility for `com.termux`; C2-A did not modify it.
- C1 supplies the platform-independent callback/parser/recovery core. C2-B adds the Android G2 BroadcastReceiver and Manifest registration; the receiver's application-scoped dispatcher factory remains uninstalled until C2-C, so no callback reaches the G2 store yet.
- `AtlasG2ExecutionDatabase` and the G2 startup recovery coordinator remain isolated; the Application does not open the G2 database and no startup recovery hook exists.
- No MainActivity/UI wiring, Termux service dispatch from the app, APK/device acceptance, PR, or merge is part of C2-A.

## Next order

1. C2-A CI is complete. Run the existing G2 Domain Tests workflow manually on the current head of `g2/createdirectory-isolated-persistence`; verify the run's head SHA exactly matches the branch head, then inspect compile/test logs and the schema artifact. C2-B is not validated until that exact SHA passes.
2. C2-B implementation source is committed and awaits exact-SHA CI validation. Do not patch the legacy receiver. C2-C remains a separate approval gate.
3. C2-C, under its own approval, wires only the isolated G2 database/repository/recovery into Application and the G2 UI path; keep active database/bootstrap behavior unchanged.
4. Device dispatch remains a separate safety gate after A/B/C CI and integration checks. The disposable fixture and full Test Card must be reviewed before any mutating CREATE phase.
5. No PR merge is authorized by these implementation approvals.

No APK installation or device-side operation is required for C2-A.