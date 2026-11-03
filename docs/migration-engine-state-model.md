# Migration Engine — Normative State Model and Recovery Policy

**Status:** Design decision for implementation review; not implementation or runtime evidence  
**Date:** 2026-11-03  
**Applies to:** Standalone plaintext-to-SQLCipher migration engine only  
**Related contracts:** [Component Contracts](migration-engine-component-contracts.md)  
**Architecture:** [Migration Engine Architecture & Recovery Protocol](migration-engine-architecture-recovery-protocol.md)

## 1. Safety invariants

1. The original plaintext source is authoritative until the final encrypted database at the source path has been reopened and verified.
2. Before any live sidecar or main database file is moved, a complete immutable recovery snapshot has been flushed, reread, and manifest-verified.
3. The engine holds one process mutex, one OS file lock, and a source-quiescence lease throughout source inspection, snapshot, promotion, restore, and cleanup decision.
4. Every non-idempotent filesystem side effect has a durable journal intent before it begins. After restart, the engine decides from both journal and observed artifacts; neither alone is sufficient.
5. Unknown, corrupt, contradictory, or fingerprint-mismatched state is `BLOCKED`. Preserve all artifacts.
6. The same provider-owned 32-byte passphrase array is passed directly to `SupportOpenHelperFactory` and bound as `byte[]` for ATTACH. The lease is not closed/zeroed until all SQLCipher and Room handles close.
7. No active app database, startup path, schema, bootstrap, or user data may be touched by the standalone implementation stage.
8. A verified encrypted target with plaintext cleanup pending is not rolled back and is never exported again; cleanup retries only.

## 2. State vocabulary

`IDLE` is an inferred condition, not a persisted journal state: no journal, no engine-owned migration artifacts, and a valid supported plaintext source.

Persisted states:

| State | Meaning |
|---|---|
| `PREPARING` | Run ID and source identity recorded; snapshot operation may be incomplete |
| `SNAPSHOT_VERIFIED` | Immutable recovery snapshot manifest verified |
| `WORKING_COPY_READY` | Disposable working copy opened/recovered/validated and sealed |
| `EXPORT_IN_PROGRESS` | SQLCipher export may have started; target may be partial |
| `OUTPUT_READY` | Export handles closed and encrypted temp file exists with a recorded fingerprint |
| `OUTPUT_VALIDATED` | Cipher integrity, structural/metadata equivalence, and exact row-multiset digest comparison passed |
| `ROOM_VALIDATED` | Encrypted staging opened through Room and supported migrations/semantic reads passed |
| `BACKUP_VERIFIED` | Recovery snapshot reverified; promotion prerequisites and source fingerprint rechecked |
| `PROMOTION_INTENT` | Durable intent to quarantine source sidecars and atomically replace source main file |
| `PROMOTED` | Observed source main file matches the validated encrypted temp fingerprint |
| `RESTORE_INTENT` | Durable intent to restore source main and sidecars from the immutable snapshot |
| `RESTORED_FROM_BACKUP` | Restored source file set and logical database verified |
| `FINAL_VERIFIED` | Final source path opens with the passphrase and passes cipher, integrity, schema, and fingerprint checks |
| `COMMITTED` | Encrypted target is authoritative; plaintext cleanup may begin |
| `CLEANUP_PENDING` | Encrypted target remains authoritative; one or more engine-owned plaintext artifacts remain |
| `CLEANED` | All engine-owned plaintext artifacts removed and directory updates synced; journal may now be cleared |

No state named `PREPARED`, `CLEANED_UP`, or generic `SUCCESS` is used. `NOT_REQUIRED` is a result, not a persisted state.

## 3. Durable write protocol

Every journal update uses this exact sequence:

1. Serialize a versioned record to a uniquely named temp file in the journal directory.
2. Flush the temp file descriptor with `FileDescriptor.sync()`.
3. Atomically rename the temp file over the journal using `android.system.Os.rename`.
4. Open the parent directory and call `android.system.Os.fsync`.
5. Only after all four steps succeed may the following side effect begin.

If step 2–4 fails, the journal transition is not considered durable. Do not start the associated side effect. Re-read journal and inventory on the next recovery. Android 15 app-private-filesystem tests must exercise each interruption point before live-source promotion can be accepted.

Journal deletion is also ordered: first persist `CLEANED`, then unlink the journal, then fsync its parent directory. If unlink succeeds but directory fsync fails, the store attempts to restore the same `CLEANED` record through the full durable write protocol before returning failure. If restoration cannot be durably confirmed, recovery must fail closed and re-inventory; it must never infer that the journal was cleared. A retry after a confirmed `CLEANED` record performs only journal deletion, never migration/export.

## 4. State transition table

| Current state / inferred condition | Preconditions and evidence | Durable next state | Permitted side effect after durable write |
|---|---|---|---|
| `IDLE` | Lock + quiescence lease; source is supported plaintext; no journal or migration artifacts; key metadata state is consistent | `PREPARING` | Create snapshot directory and copy source file set |
| `PREPARING` | Main DB and supported sidecars copied; file sync and manifest reread succeed; source file-set fingerprint unchanged | `SNAPSHOT_VERIFIED` | Create a separate working copy |
| `SNAPSHOT_VERIFIED` | Working copy opens; SQLite recovery/integrity and metadata inventory pass; working copy closed/sealed | `WORKING_COPY_READY` | Start SQLCipher export |
| `WORKING_COPY_READY` | Passphrase lease acquired; exact 32-byte array; working copy and target paths validated | `EXPORT_IN_PROGRESS` | ATTACH encrypted temp, export, DETACH, close every handle |
| `EXPORT_IN_PROGRESS` | Export returned; cursor/database/helper handles closed; temp target is a regular file | `OUTPUT_READY` | Fingerprint output and run cipher/structural/data validation |
| `OUTPUT_READY` | Temp opens with same passphrase; cipher status/integrity and SQLite integrity pass; metadata and row-multiset comparisons pass | `OUTPUT_VALIDATED` | Open a separate Room staging filename and validate |
| `OUTPUT_VALIDATED` | Room schema validation, supported Room migrations, semantic fixture reads pass; Room and SQLite handles close; staging sidecars sealed | `ROOM_VALIDATED` | Reverify recovery snapshot and source identity |
| `ROOM_VALIDATED` | Recovery snapshot manifest valid; source main/sidecars match captured source manifest; filesystem capability preflight passes | `BACKUP_VERIFIED` | Persist promotion intent |
| `BACKUP_VERIFIED` | All validation fingerprints still match; lock and quiescence lease held | `PROMOTION_INTENT` | Quarantine each present source sidecar one at a time; journal observed placement after each move |
| `PROMOTION_INTENT` | All captured sidecars are in exactly one expected location; encrypted temp fingerprint valid; source main still original or already matches encrypted target | `PROMOTION_INTENT` | If source still original, same-directory atomic rename encrypted temp over source main, then fsync source directory |
| `PROMOTION_INTENT` | After rename, source main observed to match encrypted target fingerprint | `PROMOTED` | Reopen final source path and run final cipher/integrity/schema checks |
| `PROMOTED` | Final encrypted path passes all checks and fingerprint matches; recovery snapshot still valid | `FINAL_VERIFIED` | Mark encrypted target committed |
| `PROMOTED` | Final verification fails; recovery snapshot manifest valid | `RESTORE_INTENT` | Build restore staging files from snapshot, then restore main/sidecars under lock |
| `RESTORE_INTENT` | Restored source file set and logical DB match immutable snapshot | `RESTORED_FROM_BACKUP` | Record rollback result; preserve snapshot until restore verification recorded |
| `FINAL_VERIFIED` | Final target remains valid; source snapshot and all engine-owned plaintext artifacts inventoried | `COMMITTED` | Delete engine-owned working copy, spool, quarantined sidecars, and recovery snapshot |
| `COMMITTED` | All cleanup targets identified as engine-owned | `CLEANUP_PENDING` | Begin/retry cleanup; persist each observed deletion outcome |
| `CLEANUP_PENDING` | No engine-owned plaintext artifacts remain; directory metadata synced | `CLEANED` | Clear journal |
| `CLEANED` | Journal still exists | `CLEANED` | Retry journal unlink + parent fsync only |

The repeated `PROMOTION_INTENT` state is intentional: before each sidecar move, durably record that artifact's `MOVE_INTENT`; after the move, durably record its observed `QUARANTINED` placement. Do the same for the main-file replacement intent and result. Before each cleanup deletion, durably record `DELETE_INTENT`; after deletion and directory sync, record `DELETED`. These per-artifact substates are journal fields, not top-level migration states. Do not invent a state transition that would permit the application to open the database between sidecar moves and main-file replacement.

## 5. Recovery decision table

Recovery always acquires the same lock and quiescence lease, reads the journal, and inventories all expected and unexpected artifacts before deciding. The policy itself is pure; the coordinator executes only the returned action.

| Journal state | Observed artifacts | Decision |
|---|---|---|
| Missing | No migration artifacts; supported plaintext source valid | `CLEAN_IDLE`; migration may be explicitly requested |
| Missing | Any temp, snapshot, quarantine, spool, or unexpected sidecar | `BLOCKED`; preserve all |
| Missing | Source appears encrypted or key metadata is inconsistent | `BLOCKED`; do not initialize/rotate passphrase |
| Corrupt/unsupported version | Any inventory | `BLOCKED`; never treat as missing |
| `PREPARING` | Snapshot incomplete; source file-set fingerprint unchanged | `DISCARD_INCOMPLETE_SNAPSHOT_AND_RESTART_CAPTURE`; delete only identified partial snapshot files |
| `PREPARING` | Source changed, unknown sidecar, or ambiguous snapshot ownership | `BLOCKED` |
| `SNAPSHOT_VERIFIED` | Snapshot manifest valid | `CREATE_OR_REBUILD_WORKING_COPY` |
| `WORKING_COPY_READY` | Working copy valid; no export temp | `START_EXPORT` |
| `EXPORT_IN_PROGRESS` | Temp absent or partial; snapshot and working copy valid | `REMOVE_OWNED_PARTIAL_TEMP_AND_RESTART_EXPORT` |
| `EXPORT_IN_PROGRESS` | Temp exists and appears complete | `REVALIDATE_FROM_OUTPUT_READY`; never trust file existence alone |
| `OUTPUT_READY` | Temp fingerprint valid | `RUN_OUTPUT_VALIDATORS` |
| `OUTPUT_VALIDATED` | Temp and recorded validations still match | `RUN_ROOM_STAGING_VALIDATION` |
| `ROOM_VALIDATED` | Snapshot valid; source unchanged | `VERIFY_BACKUP_AND_PROMOTION_PRECONDITIONS` |
| `BACKUP_VERIFIED` | Snapshot valid; source unchanged; temp valid | `WRITE_PROMOTION_INTENT` |
| `PROMOTION_INTENT` | Source main matches original plaintext; each sidecar is at exactly one of live/quarantine locations; temp valid | `RESUME_SIDECAR_QUARANTINE_OR_ATOMIC_REPLACE` |
| `PROMOTION_INTENT` | Source main matches encrypted temp fingerprint; sidecars are quarantined as recorded | `RECORD_PROMOTED_AND_VERIFY_FINAL_PATH` |
| `PROMOTION_INTENT` | Source main missing/unknown; snapshot valid; temp valid | `BLOCKED`; do not guess whether to complete or restore |
| `PROMOTED` | Final encrypted source valid; snapshot valid | `VERIFY_FINAL_AND_COMMIT` |
| `PROMOTED` | Final encrypted source invalid; snapshot valid | `WRITE_RESTORE_INTENT` |
| `RESTORE_INTENT` | Snapshot valid; source missing/partial/encrypted | `REBUILD_RESTORE_STAGING_AND_RESTORE` |
| `RESTORE_INTENT` | Source already matches snapshot manifest and logical DB | `RECORD_RESTORED_FROM_BACKUP` |
| `RESTORE_INTENT` | Snapshot missing/corrupt | `BLOCKED`; preserve every remaining artifact |
| `RESTORED_FROM_BACKUP` | Restored source verified | `RETURN_RESTORED_FROM_BACKUP`; do not auto-start another migration |
| `FINAL_VERIFIED` | Final target and snapshot valid | `COMMIT_AND_BEGIN_CLEANUP` |
| `COMMITTED` / `CLEANUP_PENDING` | Final encrypted target valid | `RETRY_OWNED_PLAINTEXT_CLEANUP_ONLY` |
| `CLEANED` | No owned plaintext artifacts | `CLEAR_JOURNAL_ONLY` |
| Any | Unknown file, duplicate placement, fingerprint mismatch, wrong passphrase, corrupt manifest, contradictory evidence | `BLOCKED`; preserve all |

## 6. Policy result model

`MigrationRecoveryPolicy.decide(journal, inventory)` returns a sealed `RecoveryDecision` with:

- `action`: one explicit enum action, never a free-form command;
- `requiredEvidence`: typed evidence keys that must be rechecked by the coordinator;
- `ownedArtifactsAllowedToMutate`: exact artifact IDs, empty for `BLOCKED`;
- `nextState`: optional durable state to write before action;
- `diagnosticCode`: bounded stable code.

The policy has no filesystem, database, key provider, logger, clock, or journal dependency. Same journal + inventory values produce the same decision. It cannot authorize deletion of unknown artifacts or mutation of the live source before `PROMOTION_INTENT`.

### 6.1 Mandatory policy preconditions

The pure policy implementation applies these guards before evaluating a persisted state:

- Every `ArtifactKind` must have an explicit `PRESENT` or `ABSENT` inventory entry. An omitted entry is not interpreted as absence; `UNKNOWN` or incomplete inventory is `BLOCKED`.
- Key metadata must be `CONSISTENT` for every persisted migration state. Missing, corrupt, or unknown key metadata never authorizes recovery or key regeneration.
- `SourceKind` must agree with `SOURCE_MAIN` presence. `UNKNOWN`, or a missing/present contradiction, is `BLOCKED`.
- From `PREPARING` through `BACKUP_VERIFIED`, the source must remain supported plaintext and its recorded source fingerprint must match. Any source-kind or fingerprint mismatch blocks the action.
- A valid journal must have a supported format version, nonblank run ID, and nonblank source fingerprint. From `OUTPUT_READY onward, it must also retain the encrypted-temp fingerprint.
- `OUTPUT_READY` and later export-validation states require the encrypted temporary artifact to be present and fingerprint-verified. `ROOM_VALIDATED` additionally requires the Room staging artifact.
- `PROMOTION_INTENT` distinguishes exactly two recoverable observations: the unchanged plaintext source with unambiguous sidecar placement, or an already-promoted source path positively validated against the encrypted target. Ambiguous/missing evidence blocks.
- `PROMOTED`, `FINAL_VERIFIED`, `COMMITTED`, and `CLEANUP_PENDING` require a positively validated final encrypted target before proceeding.
- `CLEANED` requires both a positively validated final encrypted target and explicit evidence that all engine-owned plaintext artifacts are absent before the journal may be cleared.
- Every nonblocked decision carries `KEY_METADATA_CONSISTENT` as required evidence. The no-journal `CLEAN_IDLE` result reports a supported plaintext source; it does not claim a journal-based fingerprint comparison.

These guards are intentionally stricter than checking whether a candidate file exists. The coordinator must independently recheck each returned evidence item immediately before executing its action.

## 7. Result semantics

- `NOT_REQUIRED`: only when a previously committed encrypted target is positively identified and reopened/verified with the existing passphrase; file appearance or a SQLCipher-looking header alone is insufficient.
- `MIGRATED`: final encrypted path verified and all engine-owned plaintext artifacts cleaned.
- `MIGRATED_BACKUP_RETAINED`: final encrypted path verified, but one or more plaintext cleanup targets remain; durable state is `CLEANUP_PENDING`.
- `RECOVERED`: a prior run was safely advanced or restored; this call does not start a new migration.
- `BLOCKED`: ambiguity, corruption, unsupported artifact, or missing evidence; no destructive action.
- `FAILED_SOURCE_PRESERVED`: failure before promotion and source fingerprint still matches original source.
- `RESTORED_FROM_BACKUP`: interrupted promotion was rolled back and restored source verified.

## 8. Required test properties before engine acceptance

- Every legal transition succeeds only with all required evidence.
- Every illegal transition is rejected.
- Journal intent is durable before each non-idempotent side effect.
- Injected crash after every journal write and every individual filesystem operation yields either a verifiably safe resumable state or `BLOCKED`.
- Recovery is idempotent.
- Unknown/corrupt artifacts are never deleted.
- No key material, SQL bind values, row values, private paths, or arbitrary exception messages appear in journal/diagnostics.
- Same 32-byte passphrase array identity is maintained through factory and ATTACH; lease zeroization occurs only after all handles close.
- Cancellation before promotion leaves a resumable state; cancellation after promotion intent is deferred.
- Cleanup failure never causes re-export or rollback of a verified encrypted target.
- No test opens or modifies `atlas-executions.db` from the application context; fixtures use isolated temporary directories and explicit injected dependencies.

## 9. Explicit limits

This model is not runtime evidence for Android rename/fsync durability, WAL/rollback-journal copying, SQLCipher export, Room migration, or app integration. Those remain separate tests. It does not authorize changing the active database, app bootstrap, schema, user data, or workflow triggers.
