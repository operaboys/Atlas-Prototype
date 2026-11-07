# Atlas — SQLite to SQLCipher Migration Engine Architecture & Recovery Protocol

**Status:** Design Candidate — implementation blocked pending review/approval  
**Date:** 2026-11-02  
**Design branch:** `design/sqlite-sqlcipher-migration-engine`  
**Base commit:** `50aba4fac1a3f3702803873f8a959ef83c0c09cc`  
**Scope:** Standalone migration engine only. No application bootstrap or active database-path change.

---

## 1. Purpose and non-negotiable constraints

Convert the existing plaintext Room/SQLite database into an SQLCipher-encrypted database without losing, silently dropping, or inventing any persisted record.

The migration engine must be independently testable and recoverable after process death at every durable boundary.

Hard constraints:

1. The current application database remains at `atlas-executions.db` and continues to be opened by the existing plaintext Room builder until a separate integration stage is approved.
2. The migration engine must not be called from `AtlasPrototypeApplication.onCreate()` in this stage.
3. The original database file and its logical contents remain the authoritative source until a fully exported, validated, recoverable encrypted replacement is ready for atomic promotion.
4. No destructive cleanup is allowed before successful verification of the promoted encrypted database.
5. Recovery must derive truth from the durable journal **and** observed files, fingerprints, and database readability. A lone `migrationComplete` boolean is insufficient.
6. Any ambiguous or contradictory state fails closed. Never guess which file is authoritative and never silently create a fresh database or rotate the passphrase.
7. No plaintext row data, SQL values, passphrases, or key material may enter logs or the migration journal.
8. The engine owns and closes every database handle and file descriptor it opens. It must not run while Room or another process can write to the source database.

This design is an implementation contract candidate, not a claim that migration is already implemented.

## 2. Evidence and current implementation baseline

### 2.1 Verified repository state

Historical design baseline (2026-11-02): this document was initially drafted against `g2/privacy-hardening` at `50aba4fac1a3f3702803873f8a959ef83c0c09cc`. That branch snapshot described an older Room v2 Execution database. It is retained here as design history only; it is not the current D1 implementation baseline.

### 2.1 Current implementation baseline — reconciled 2026-11-08

The current active D1 branch is `observability/phase-d1-dispatcher` at commit `ce325065338e41dca281848952619207b1c75562`.

Verified from that exact branch:

- `AtlasPrototypeApplication.executionDatabase` opens `atlas-executions.db` through the ordinary Room builder. No SQLCipher factory is wired into the active application database.
- `AtlasExecutionDatabase` is Room schema **version 1** and declares exactly one entity: `DirectoryExecutionEntity`.
- The only persisted Execution table is `directory_executions`. There is no `execution_events` table in this D1 schema.
- The checked-in schema baseline is `app/schemas/org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase/1.json`, with identity hash `73b9b7d5b672e4b2665a7fb72e3b23b9`.
- The table columns are `executionId` (TEXT primary key), `status`, `createdLocationReference`, `createdLocationKind`, `errorCategory`, `errorSource`, `errorUserMessage`, `errorTechnicalDetails`, `parentReferenceId`, `parentKind`, `parentProvenance`, `directoryName`, `conflictPolicy` (nullable TEXT fields), and `revision` (non-null INTEGER). The checked-in schema declares no indexes, foreign keys, or views.
- The active application still performs startup recovery through `ExecutionStartupRecovery`; this is not evidence of SQLCipher migration or encryption.
- The earlier Room v2 / `execution_events` description below is superseded for current D1. Do not build migration fixtures, row expectations, or Room staging assertions from that historical schema.

### 2.2 Current D1 schema facts relevant to validation

The migration source fixture for the active Execution database must start from the exact Room v1 schema above, including its Room identity hash and the complete `directory_executions` row shape. The source schema is not to be upgraded to v2 as part of raw SQLite-to-SQLCipher export. Any future Room schema change requires its own approved source commit, checked-in schema export, and explicit migration contract.

The separate Observability Journal database is not part of this Execution DB migration source. Its current Kotlin database class declares Room version 2 and entity `observability_journal_events`, while the checked-in Journal schema history on the active D1 branch currently contains only v1 (`observability_execution_events`, identity hash `895f0daa700e841b094052e9d18e7918`). The v1→v2 Journal migration is a separate database/schema concern. The generated v2 Room schema is available in G2 Domain Tests run #57 artifact `room-schema-v1` (artifact ID `13591977378`); that generated artifact is not the same thing as a committed v2 schema file. Do not conflate Journal v2 with Execution DB schema version.

- `EncryptedAtlasExecutionDatabaseFactory` and the passphrase provider are isolated infrastructure; their existence does not mean the active Execution DB is encrypted or migrated.
- The established SQLCipher contract remains the existing 32-byte passphrase-mode array passed directly to `SupportOpenHelperFactory`. No key-format conversion is in scope.

### 2.3 Canonical architecture constraints

This design follows the supplied canonical documents:

- `10_Technical_Implementation.md`, §15 Persistence Boundary: domain code must not depend on storage technology.
- §17–23: errors, cancellation, unknown outcomes, side-effect classification, retry policy, concurrency, and state ownership must be explicit.
- §26–30: use unit, contract, integration, device, and critical-flow tests at the appropriate boundaries.
- §31–32: diagnostics must be useful but must not leak secrets or unnecessary user data.
- §35 Migration Strategy: do not silently mutate persisted data without a migration strategy.
- §36–38: security baseline, destructive-operation recovery, and resource ownership.
- §54–55: component/feature completion requires failure behavior, tests, lifecycle ownership, and recovery.
- `09_Validation_Gates.md`, G6: recovery must exist, destructive retry must not be automatic, and unknown state must not be mislabeled.

The design does not change canonical architecture or mark any validation gate as passed.

## 3. Scope boundaries

### Included

- A standalone migration coordinator and explicit state machine.
- Exclusive database-maintenance ownership.
- Stable source snapshot and recoverable plaintext backup.
- SQLCipher export into a temporary encrypted database.
- Structural, cryptographic, and logical data validation.
- Room compatibility validation against the encrypted staging database.
- Atomic promotion with crash-safe sidecar handling.
- Restart recovery and deterministic recovery decisions.
- Fault-injection, instrumentation, and device acceptance contracts.
- Privacy-bounded diagnostics and post-validation cleanup behavior.

### Explicitly excluded

- Changing `AtlasPrototypeApplication.executionDatabase`.
- Calling migration automatically at application startup.
- Replacing the current database factory or repository.
- Changing Room entities, domain contracts, schema semantics, or event retention policy.
- Key rotation, passphrase recovery, or recovery from loss of the Android Keystore wrapping key.
- Cloud backup, export, sync, or multi-device migration.
- Claiming forensic/physical erasure of flash storage.
- Automatically deleting or overwriting any ambiguous artifact.

## 4. Proposed component architecture

The engine should depend on narrow interfaces so its state machine can be unit-tested without Android or SQLCipher.

```text
StandaloneDatabaseMigrationEngine
  ├── MigrationLock
  │     └── process + OS-level exclusive lock
  ├── MigrationJournalStore
  │     └── atomic, durable state records
  ├── MigrationFileOps
  │     └── copy / hash / fsync / atomic rename / sidecar quarantine
  ├── SourceSnapshotter
  │     └── consistent SQLite main + WAL / rollback-journal snapshot
  ├── SqlCipherExportAdapter
  │     └── plaintext snapshot → encrypted temporary database
  ├── DatabaseEquivalenceVerifier
  │     └── schema + metadata + exact logical row equivalence
  ├── EncryptedDatabaseVerifier
  │     └── key, cipher status, page integrity, SQLite integrity
  ├── RoomStagingValidator
  │     └── open encrypted staging file through current Room schema
  └── MigrationRecoveryPolicy
        └── journal + observed artifacts → safe action
```

The engine must not expose SQLCipher or Android file APIs to domain code. It returns a typed migration outcome and a bounded diagnostic code.

Suggested package boundary:

`infrastructure.persistence.migration`

Suggested top-level API shape (names illustrative; implementation signatures remain open):

```kotlin
interface DatabaseMigrationEngine {
    fun inspectAndRecover(): MigrationRecoveryReport
    fun migrate(): DatabaseMigrationResult
}
```

The API must distinguish at least:

- `NOT_REQUIRED` — source is already the verified encrypted target.
- `MIGRATED` — encrypted database promoted and verified; plaintext backup cleanup completed.
- `MIGRATED_BACKUP_RETAINED` — encrypted target verified, but plaintext backup cleanup remains pending.
- `RECOVERED` — a prior interrupted operation was safely completed or rolled back.
- `BLOCKED` — ambiguous, corrupt, or unsupported state; no destructive action taken.
- `FAILED_SOURCE_PRESERVED` — migration failed before promotion; original source remains authoritative.
- `RESTORED_FROM_BACKUP` — interrupted promotion was rolled back using the verified source snapshot.

A result must never report `MIGRATED` merely because an output file exists.

## 5. Filesystem layout and artifact ownership

The actual source remains:

`context.getDatabasePath("atlas-executions.db")`

Proposed artifacts:

| Artifact | Location | Purpose |
| --- | --- | --- |
| Source DB | Existing database directory | Current authoritative plaintext DB until promotion |
| Encrypted temporary DB | Same directory as source; deterministic migration-owned suffix | Allows same-filesystem atomic rename |
| Migration journal | `noBackupFilesDir` | Durable state and fingerprints; no secrets |
| Migration lock | `noBackupFilesDir` | Prevent concurrent migration attempts |
| Plaintext recovery snapshot | `noBackupFilesDir` | Recoverable copy of source DB and relevant sidecars |
| Working plaintext snapshot | `noBackupFilesDir` | Disposable copy used for export and validation |
| Sidecar quarantine | `noBackupFilesDir` | Holds live source sidecars during promotion window |
| Temporary digest/spool files | `noBackupFilesDir` | Bounded-memory row-equivalence verification |

The plaintext recovery snapshot must be stored under Android's no-backup area, not in an automatically backed-up location. It remains app-private. The encrypted output temporary file must be beside the source because atomic rename must occur within the same filesystem/directory.

The exact filenames must include a migration run identifier recorded in the journal. Only one active run is permitted.

### SQLite sidecars

The engine must explicitly account for:

- `atlas-executions.db-wal`
- `atlas-executions.db-shm`
- `atlas-executions.db-journal`

A stale plaintext WAL must never be left beside the newly promoted encrypted database. SQLite may otherwise attempt to interpret a sidecar against the replacement file.

The recovery snapshot must preserve the main DB and any relevant WAL or rollback-journal file captured while the source is quiescent. The SHM file is transient coordination state and is not treated as the authoritative data copy; SQLite can rebuild it. The live sidecars must be quarantined before the main-file replacement, and recovery must own the entire interval until the new database is verified or the source snapshot is restored.

No sidecar is deleted merely because it is unexpected. Unknown files are preserved and cause a blocked state pending inspection.

## 6. Exclusivity and consistent source snapshot

Migration is a mutating, exclusive maintenance operation.

Before snapshotting:

1. Acquire a process-wide migration mutex.
2. Acquire an OS-level exclusive lock on the migration lock file. A second engine instance or process must fail to acquire it.
3. Require an application-level database access barrier that prevents new Room handles and waits for all existing Room transactions/connections to close.
4. Confirm that no active source database handle is owned by this process.
5. Enumerate the source main file and known SQLite sidecars.
6. Record a source file-set fingerprint.

A file lock alone is not proof that Room has closed its SQLite connection. The future application integration must provide the database access barrier before any Room database instance is created. That integration is explicitly out of scope for this design commit.

### Snapshot protocol

To keep the live source untouched during export:

1. Copy the source main DB and any present WAL/rollback-journal sidecars into the no-backup recovery snapshot.
2. Flush every copied file to durable storage and write a manifest containing file names, byte lengths, and SHA-256 hashes.
3. Re-read and verify the copied files against the manifest.
4. Recheck the live source file-set fingerprint. If it changed during snapshotting, discard only the incomplete snapshot and retry from a newly quiesced source; do not proceed.
5. Create a separate working copy from the verified recovery snapshot.
6. Open and validate the working copy using the pinned SQLite/SQLCipher implementation. Let SQLite recover any committed WAL state on the working copy only; checkpoint/close the working copy before export if required.
7. Before copying/exporting, a space planner must estimate peak required capacity for the immutable snapshot, working copy, encrypted output, Room migration/WAL overhead, and digest spool. If the conservative reserve is unavailable, abort before any live-source mutation.
8. The recovery snapshot remains immutable until migration is committed or restored.

The live source database and its sidecars are not checkpointed, rewritten, or deleted during export. The only live-source filesystem transition occurs in the promotion protocol after all staging validations and backup checks pass.

If a hot rollback journal, inconsistent WAL, unsupported sidecar combination, or source corruption prevents a reliable snapshot, return `FAILED_SOURCE_PRESERVED` or `BLOCKED`; never guess.

## 7. SQLCipher export contract

Pinned dependency in the current prototype is:

- `net.zetetic:sqlcipher-android:4.15.0@aar`
- `androidx.sqlite:sqlite:2.6.2`
- Room `2.6.1`

The migration adapter must be implemented against this exact artifact, not against a newer README or a legacy SQLCipher Android package.

High-level operation:

1. Open the working plaintext snapshot through SQLCipher without applying an encryption key to the plaintext main database.
2. Attach a new temporary encrypted database using the existing 32-byte passphrase array from `DatabasePassphraseProvider`, preserving the established passphrase-mode semantics. Do not convert the bytes to another key representation.
3. Execute `sqlcipher_export` for the attached encrypted database.
4. Detach the encrypted database.
5. Close all database handles.
6. Reopen the temporary database through the existing `SupportOpenHelperFactory` path using the same 32-byte passphrase array, then perform cryptographic and logical validation.

The expected SQLCipher operation is based on the documented `ATTACH DATABASE ... KEY ...`, `SELECT sqlcipher_export(...)`, and `DETACH DATABASE ...` flow. The candidate statement is `ATTACH DATABASE ? AS encrypted KEY ?`, binding the path and the original passphrase as values (the key parameter must retain established byte-array passphrase semantics). Execute `SELECT sqlcipher_export('encrypted')` through a result-capable query API and close its cursor; `execSQL` is documented for non-result statements. Never interpolate the path or key into SQL. This exact byte-array ATTACH/export/reopen behavior requires Android instrumentation proof.

Important SQLCipher behavior that the implementation must explicitly handle:

- `sqlcipher_export` copies schema objects and data, including triggers and virtual tables.
- It does **not** copy `user_version`; the target must receive the source value explicitly.
- It does **not** transfer `auto_vacuum`; configure the target alias before export when the source uses a non-default value.
- Preserve `application_id` explicitly if present.
- Do not assume that copying schema/data automatically preserves every database-level PRAGMA.
- Do not change Room schema version as part of the raw encryption export. Room schema migration is validated separately on the encrypted staging copy.

The implementation must inspect and preserve all source metadata relevant to the current Room database and the pinned SQLCipher version. Any additional non-default database setting discovered in fixtures or production evidence must be added to the explicit preservation contract before implementation is considered complete.

### Passphrase lifecycle

Use the existing provider and preserve its 32-byte array as the SQLCipher passphrase-mode input. Do not introduce a second key store, generate a second key, or convert between passphrase and Raw Key formats.

- Never persist the passphrase, wrapped passphrase, or IV in the journal, manifest, temporary text file, or logs.
- Keep key representations short-lived and clear owned copies in `finally` blocks.
- Exact 4.15.0 source inspection confirms `SupportOpenHelperFactory` stores the supplied `byte[]` reference directly; `SupportHelper` passes that same reference to `SQLiteOpenHelper`, which stores it in `mPassword`. Neither factory nor helper clears the array on `close()`. The migration/staging owner must therefore own the mutable array, close all Room/helper/database handles, then explicitly zero its owned buffers. Room opens lazily, so do not clear before the helper has consumed the key.
- Missing or undecryptable wrapping metadata is a hard failure. Do not rotate or recreate a key when encrypted artifacts may already exist.

## 8. Validation contract — no row-count-only acceptance

Validation is layered. Every layer must pass before promotion.

### 8.1 Source preconditions

- Source file exists and is a regular app-private file.
- Source is readable as the expected plaintext SQLite database.
- Source `PRAGMA integrity_check` returns exactly the success result.
- `PRAGMA foreign_key_check` returns no violations.
- Database metadata and schema version are readable.
- Snapshot manifest matches the copied source file set.

### 8.2 Structural and metadata equivalence

Compare source working snapshot and encrypted output:

- Room `user_version`.
- `application_id`.
- `auto_vacuum` setting and any other setting explicitly designated for preservation.
- All schema objects: tables, indexes, views, triggers, and virtual-table declarations, including their SQL definitions and relevant internal metadata.
- Table names and column definitions.
- Required indexes, including the unique `execution_events(executionId, sequence)` index when present.
- Sequence state such as `sqlite_sequence` when present.
- Row counts for every table, used as a diagnostic cross-check but never as the sole proof.

### 8.3 Exact logical row equivalence

A count comparison is insufficient: two databases can have the same row count while one row is missing and another duplicated.

For every table, compare a deterministic multiset of row fingerprints. Each row encoding must include:

- Column count and stable column order.
- SQLite storage class for every value (`NULL`, integer, real, text, blob).
- Length-prefixed value bytes, preserving empty values, embedded NULs, and BLOB contents.
- A cryptographic digest (SHA-256) over the canonical row encoding.

Compare sorted digest multiplicities per table, not merely XOR or sum aggregates. The verifier must be streaming/bounded-memory; use a disk-backed digest spool or an equivalently rigorous algorithm. Do not write raw row values to the spool. Delete spool files only after the verification result is durably recorded.

Test duplicate rows in tables without primary keys, NULLs, empty strings, empty BLOBs, embedded NULs, non-ASCII text, integer/real storage classes, and large BLOBs.

### 8.4 Encrypted database validation

After export and after closing the writer:

- Open the temporary database with the expected passphrase.
- `PRAGMA cipher_status` must return `1`.
- `PRAGMA cipher_integrity_check` must return no error rows.
- `PRAGMA integrity_check` must return exactly the success result.
- `PRAGMA foreign_key_check` must return no violations.
- A wrong passphrase must fail to read the schema.
- A plaintext SQLite header sentinel must not be present at the start of the encrypted file.
- Reopen in a fresh database handle/process where possible; do not rely on the same connection that performed export.

A missing result, unexpected PRAGMA value, exception, or unreadable schema is a failure, not a warning.

### 8.5 Room staging validation

After raw schema/data equivalence has passed, open the encrypted staging file under a temporary database name using the existing Room entity model, SQLCipher factory, and registered Room migrations.

- Room must validate the schema successfully.
- The current schema migration path must complete successfully (currently v1→v2 where applicable).
- Every pre-existing `directory_executions` projection must be readable and equal to its source semantic value.
- Existing `execution_events` rows must be preserved exactly when present.
- Newly created Room migration structures must match the checked-in Room schema for the target version.
- Repository reads for all fixture execution IDs must succeed.
- Close Room fully; checkpoint the staging WAL on the staging copy if required; ensure no non-empty WAL, active SHM, or rollback journal remains before the final staging fingerprint is recorded.

This stage validates compatibility; it does not connect the active application database path.

### 8.6 Final staging seal

Before promotion:

- Close all SQLite, SQLCipher, and Room handles.
- Confirm no active writer or open sidecar remains for the staging file.
- Flush the encrypted file and parent directory.
- Compute final encrypted file length and SHA-256.
- Persist the validated fingerprint in the migration journal.
- Reopen and recheck the final staging file after close if the implementation or filesystem requires it.

## 9. Durable migration journal

The journal is a versioned record, not a boolean. Store it with Android `AtomicFile` or an equivalent implementation that provides atomic replacement and durable flush semantics.

Minimum fields:

- Journal format version.
- Migration run ID.
- State.
- Source database logical name.
- Captured source file-set manifest and hashes.
- Recovery snapshot manifest and hashes.
- Working snapshot identity.
- Encrypted temporary filename.
- Encrypted output hash and length after validation.
- Passphrase/key metadata identity only (never the key or wrapped secret).
- SQLCipher version and Room schema version observed.
- Last completed durable transition and timestamp.
- Bounded failure code / retry classification.

Journal writes must be atomic and flushed before the engine performs the side effect associated with the next state. Parent directory metadata must be flushed after critical file creation, rename, or deletion.

If the journal is missing or corrupt while migration artifacts exist, do not treat the system as a clean first run. Inspect artifacts read-only and return `BLOCKED` unless a recovery decision is unambiguous and backed by verified manifests.

## 10. State machine

```text
IDLE
  │ acquire exclusive lock; inspect source and artifacts
  ▼
PREPARED
  │ snapshot source + sidecars; manifest and fsync
  ▼
SNAPSHOT_VERIFIED
  │ create working copy; recover/validate working SQLite snapshot
  ▼
EXPORT_IN_PROGRESS
  │ ATTACH + sqlcipher_export + DETACH; close all handles
  ▼
OUTPUT_READY
  │ raw structural, metadata, row-equivalence and cipher checks
  ▼
OUTPUT_VALIDATED
  │ open encrypted staging copy through Room; run Room migrations
  ▼
ROOM_VALIDATED
  │ seal temp file; create/verify recoverable backup and promotion plan
  ▼
BACKUP_VERIFIED
  │ persist PROMOTION_INTENT; quarantine live source sidecars
  ▼
PROMOTION_INTENT
  │ atomic same-directory replacement of source main file by encrypted temp
  ▼
PROMOTED
  │ reopen final encrypted path; verify cipher + file fingerprint
  ├── verification fails; persist RESTORE_INTENT
  │       │ rebuild source main + sidecars from verified snapshot
  │       ▼
  │   RESTORED_FROM_BACKUP
  ▼
FINAL_VERIFIED
  │ mark COMMITTED; then perform best-effort logical cleanup
  ▼
COMMITTED / CLEANUP_PENDING
  │ cleanup confirmed
  ▼
CLEANED
```

### Transition rules

| From | Required evidence before transition | Side effect allowed next |
| --- | --- | --- |
| IDLE | Exclusive lock; known source identity; no ambiguous prior artifacts | Create journal |
| PREPARED | Recovery snapshot files copied, fsynced, and manifest-verified | Build working copy |
| SNAPSHOT_VERIFIED | Working snapshot opens; integrity and source metadata readable | Export to temp |
| EXPORT_IN_PROGRESS | Export, detach, close all handles | Persist OUTPUT_READY |
| OUTPUT_READY | Temp reopens with the expected key and basic cipher access succeeds | Run raw structural, metadata, cryptographic, and row-equivalence validation |
| OUTPUT_VALIDATED | Raw equivalence and cryptographic validation recorded | Room staging validation |
| ROOM_VALIDATED | Room schema and semantic repository reads pass; all handles closed | Verify backup and promotion prerequisites |
| BACKUP_VERIFIED | Recoverable snapshot manifest verified; source and sidecar set rechecked | Persist promotion intent |
| PROMOTION_INTENT | All validation fingerprints still match; lock held | Quarantine sidecars and atomic replace |
| PROMOTED | Source path matches encrypted output fingerprint | Final-path encrypted verification |
| RESTORE_INTENT | Verified recovery snapshot exists; source restoration is required | Restore staged plaintext main file and required sidecars |
| RESTORED_FROM_BACKUP | Restored source file set and logical database validate | Record rollback result and release lock |
| FINAL_VERIFIED | Final path opens with key and passes checks; backup still valid | Commit and cleanup |
| COMMITTED | Encrypted DB authoritative; cleanup outcome recorded | Remove temporary plaintext artifacts |
| CLEANUP_PENDING | Encrypted DB remains valid; backup deletion failed | Retry cleanup only; never rerun export |
| CLEANED | No engine-owned plaintext snapshot/working/spool artifacts remain | Release lock |

A state is written durably before its corresponding non-idempotent filesystem operation. On recovery, the engine verifies the observed result before repeating or advancing the operation.

## 11. Crash recovery decision table

Recovery always runs under the same exclusive lock and begins with a read-only inventory of source, temp, backup, sidecars, journal, and fingerprints.

| Journal / observed condition | Recovery decision |
| --- | --- |
| No journal and no migration artifacts; source valid plaintext | `IDLE`; migration may be started |
| No journal but any temp, backup, quarantine, or sidecar anomaly exists | `BLOCKED`; preserve all files |
| `PREPARED` / snapshot incomplete; source fingerprint unchanged | Discard only incomplete snapshot artifacts and restart snapshot |
| `SNAPSHOT_VERIFIED`; source snapshot manifest valid | Rebuild disposable working copy if needed and continue |
| `EXPORT_IN_PROGRESS`; temp absent or invalid; source and backup valid | Delete only invalid temp, then restart export from working snapshot |
| `EXPORT_IN_PROGRESS`; temp is fully valid despite stale journal | Re-run all validators; advance only if every check passes |
| `OUTPUT_READY` / `OUTPUT_VALIDATED`; source unchanged and temp valid | Continue Room staging validation; do not re-export |
| `ROOM_VALIDATED`; source unchanged, temp valid, backup not yet verified | Verify/create backup and continue |
| `BACKUP_VERIFIED`; source still plaintext and temp valid | Persist promotion intent and continue |
| `PROMOTION_INTENT`; source main still matches its original plaintext hash and every captured sidecar is found either at its live path or its exact quarantine path (never both) | Finish sidecar quarantine if needed, then retry atomic replace |
| `PROMOTION_INTENT`; source main matches encrypted temp fingerprint and sidecars are quarantined | Promotion happened before crash; mark `PROMOTED` and verify final path |
| `PROMOTION_INTENT`; source main missing/unknown, backup valid, temp valid | Prefer completing promotion from validated temp; if temp fails, persist `RESTORE_INTENT` and restore snapshot |
| `PROMOTED`; final encrypted source valid and backup valid | Continue final verification |
| `PROMOTED`; final encrypted source invalid but backup valid | Persist `RESTORE_INTENT`; rebuild plaintext source main + sidecars from snapshot and report `RESTORED_FROM_BACKUP` |
| `RESTORE_INTENT`; source already matches verified snapshot manifest | Mark `RESTORED_FROM_BACKUP` |
| `RESTORE_INTENT`; source missing, partial, or still encrypted; snapshot valid | Rebuild restore staging files from snapshot and retry recoverable restoration |
| `RESTORE_INTENT`; snapshot missing or invalid | `BLOCKED`; preserve all remaining artifacts |
| `FINAL_VERIFIED`; encrypted source valid, backup valid | Mark committed and proceed to cleanup |
| `COMMITTED`; backup still exists | Retry cleanup only; never re-export or replace the DB |
| `CLEANUP_PENDING`; encrypted source valid | Retry deletion of engine-owned plaintext backup/snapshot artifacts |
| Any fingerprint mismatch, wrong key, unknown file, corrupt journal, missing verified backup during an incomplete promotion, or contradictory state | `BLOCKED`; preserve every candidate source and require explicit inspection |

### Recovery invariants

- At every point before promotion, the original live source remains authoritative.
- Before any live-source sidecar is moved, a verified recovery snapshot exists.
- During the promotion window, the migration lock prevents Room from opening the source path.
- After promotion, either the encrypted target is verified or the plaintext recovery snapshot is available to restore.
- A file is never deleted if it may be the only valid copy of user data.
- Recovery does not generate a new passphrase to make an encrypted file appear recoverable.
- Repeated recovery runs are idempotent.
- A failed cleanup never triggers a second export or an automatic rollback of an already verified encrypted database.

## 12. Atomic promotion and rollback

Promotion is permitted only after raw data equivalence, cryptographic validation, Room staging validation, final temp sealing, and recovery snapshot verification have passed.

1. Reacquire/reconfirm the exclusive database maintenance barrier and migration lock.
2. Recheck source main + sidecar fingerprint against the captured source manifest. Any change aborts promotion.
3. Persist `PROMOTION_INTENT` durably.
4. Move live source WAL/SHM/rollback-journal sidecars into the migration-owned quarantine area one at a time. After each move, flush both affected directories and record the observed placement. Do not delete them.
5. Atomically rename the encrypted temp main file over the source main file using a same-directory atomic replace operation.
6. Flush the source directory metadata.
7. Persist `PROMOTED`.
8. Reopen the final source path using the passphrase and repeat cipher status, page integrity, SQLite integrity, schema, and fingerprint checks.
9. If final verification fails, first persist `RESTORE_INTENT`. Rebuild the source main file and required WAL/rollback-journal sidecars from the immutable verified snapshot into staging files, then restore under the lock. Verify the restored source file set and logical database before recording `RESTORED_FROM_BACKUP`.
10. Only after final encrypted verification may the engine record `COMMITTED`.

If the platform/filesystem cannot guarantee atomic same-directory replacement, promotion must fail before touching the source. No non-atomic copy-overwrite fallback is allowed.

Because sidecars and the main DB are separate files, the sidecar quarantine + main-file rename is a recoverable multi-file transaction, not a single filesystem-atomic operation. The journal and recovery protocol own the entire interval. The application must remain blocked from opening the DB until recovery has resolved it.

## 13. Failure handling and diagnostics

Failures are classified into bounded categories:

- `LOCK_UNAVAILABLE`
- `SOURCE_MISSING`
- `SOURCE_BUSY`
- `SOURCE_CORRUPT`
- `SNAPSHOT_INCOMPLETE`
- `EXPORT_FAILED`
- `OUTPUT_KEY_REJECTED`
- `OUTPUT_CIPHER_INVALID`
- `DATA_MISMATCH`
- `ROOM_SCHEMA_INVALID`
- `BACKUP_INVALID`
- `ATOMIC_REPLACE_UNAVAILABLE`
- `PROMOTION_AMBIGUOUS`
- `FINAL_VERIFY_FAILED`
- `KEY_METADATA_UNAVAILABLE`
- `JOURNAL_CORRUPT`
- `CLEANUP_PENDING`

Diagnostics may include migration run ID, phase, bounded error code, SQLCipher version, Room version, file existence/length, and success/failure of verification stages.

Never log:

- passphrase, wrapped passphrase, IV, Keystore material;
- SQL statement values or row content;
- execution IDs or private user data unless a separate approved diagnostic contract requires them;
- full absolute private paths when a stable artifact label is sufficient.

A failure before promotion returns `FAILED_SOURCE_PRESERVED` when the source fingerprint remains intact. An ambiguous state returns `BLOCKED`, not success or a generic failure.

## 14. Plaintext backup cleanup and erasure limits

The recovery snapshot is retained until the encrypted target at the final path has passed all final checks. It is stored in `noBackupFilesDir` and excluded from Android cloud backup.

After final verification:

1. Record `COMMITTED`.
2. Remove working plaintext copies, digest spools, quarantined source sidecars, and the recovery snapshot using app-managed logical deletion.
3. Flush directory metadata and record cleanup outcome.
4. If deletion fails, return `MIGRATED_BACKUP_RETAINED` / `CLEANUP_PENDING`; do not claim complete plaintext cleanup and do not re-run export.

Deleting a file on flash storage is not a guarantee of forensic or physical erasure. The implementation and UI/diagnostics must not claim otherwise. The purpose of cleanup is to remove app-managed plaintext copies from the filesystem namespace after the encrypted target is verified.

## 15. Test architecture and acceptance matrix

Testing must include unit/state-machine tests, filesystem integration tests, SQLCipher instrumentation tests, Room compatibility tests, and Android device tests. A green build alone is not sufficient.

### 15.1 Unit / contract tests

- Every state transition accepts only its required evidence.
- Illegal transitions are rejected.
- Journal serialization/versioning and corrupt-journal behavior.
- Journal atomic-write failure before and after file operations.
- Repeated `inspectAndRecover()` is idempotent.
- Recovery matrix covers every state and contradictory artifact combination.
- No passphrase or raw row value appears in journal or diagnostics.
- Lock contention blocks a second migration engine instance.
- Cancellation is not permitted during the promotion critical section; before promotion it may stop safely while preserving source and artifacts.

### 15.2 Filesystem fault-injection tests

Inject process interruption/failure:
- before and after every journal write;
- during every source/sidecar snapshot copy;
- after each individual live-sidecar quarantine move;
- during every restore staging copy and restore rename;
- after file data flush but before directory flush;
- during working-copy creation;
- during temp creation/export/detach/close;
- during backup verification;
- before and after sidecar quarantine;
- immediately before and after atomic replace;
- before and after final directory fsync;
- before and after `PROMOTED`, `FINAL_VERIFIED`, and `COMMITTED`;
- during each cleanup deletion.

For each interruption, restart a fresh engine instance and assert one of: safe continuation, safe restoration, or explicit `BLOCKED`. No test may accept silent data loss.

### 15.3 SQLCipher / data fixtures

Fixtures must cover:
- the current D1 Execution Room schema v1 exactly as checked in: one `directory_executions` table, identity hash `73b9b7d5b672e4b2665a7fb72e3b23b9`, all 14 declared columns, and no `execution_events` table;
- multiple Execution rows, including nullable request/error/location fields and distinct revision values;
- empty database and empty `directory_executions` table;
- any later Room schema only when pinned to an explicit approved source commit and its checked-in schema JSON; do not infer a v2 Execution source from the separate Journal DB;
- duplicate rows in a table without a primary key;
- NULL, empty text, empty BLOB, embedded NUL, Unicode text;
- integer and real storage classes;
- large BLOB values;
- indexes, unique indexes, views, triggers, and foreign keys where present;
- `sqlite_sequence`, `application_id`, non-default `auto_vacuum`, and non-default `user_version`;
- source in WAL mode with committed uncheckpointed rows;
- source with rollback journal;
- corrupt source, corrupt temp, truncated output, and wrong passphrase.

### 15.4 Required assertions

- Every source logical row is represented exactly once in the encrypted output before Room schema migration.
- No unexpected row appears.
- All schema objects and required database metadata are preserved or transformed only by an explicit Room migration.
- `cipher_status = 1`; `cipher_integrity_check` has no errors; `integrity_check = ok`.
- Wrong passphrase is rejected.
- The encrypted file does not expose the plaintext SQLite header.
- Room can open the encrypted staging database and repository reads preserve all pre-existing semantic records.
- The live source file set and hashes remain unchanged throughout snapshot, export, and validation; only the documented promotion transaction may replace/quarantine live source files.
- Every crash point recovers without losing the only valid copy.
- No migration path opens the production Room database before recovery has completed.

### 15.5 Device acceptance

Run on the supported Android device/emulator matrix, including the project's Android 15 AOSP ATD CI target and a real Android device before application integration.

Record:
- device model and API level;
- SQLCipher artifact/version and ABI;
- source DB schema/version and fixture size;
- migration duration and peak memory;
- each crash injection point and recovery result;
- source/output row and schema verification summary;
- final encrypted reopen result;
- backup cleanup result.

No user data or secrets are included in the evidence bundle.

## 16. Definition of Done for the standalone engine

The engine is not done until all are true:

- [ ] An ADR covering the persistence/security-sensitive migration behavior is reviewed and accepted under canonical §57 before implementation begins.
- [ ] Architecture and state machine reviewed and approved.
- [ ] Implementation remains isolated from `AtlasPrototypeApplication`.
- [ ] Exclusive lock and database-access barrier contract implemented and tested.
- [ ] Snapshot and recoverable backup include all relevant source sidecars.
- [ ] SQLCipher export uses the pinned 4.15.0 artifact and safe parameter handling.
- [ ] Database metadata omitted by `sqlcipher_export` is explicitly preserved.
- [ ] Raw schema and exact row-multiset equivalence pass.
- [ ] SQLCipher page integrity, cipher status, and SQLite integrity checks pass.
- [ ] Room staging validation passes for supported source schema versions.
- [ ] Atomic promotion is proven on the target Android filesystem.
- [ ] Every defined crash/interruption test passes after fresh-process recovery.
- [ ] Rollback from a failed promoted target is proven using the verified snapshot.
- [ ] No plaintext backup is deleted before final encrypted verification.
- [ ] Cleanup outcome is explicit; no physical-erasure claim is made.
- [ ] CI and Android device acceptance evidence are recorded.

Only after this DoD passes may a separate change propose wiring migration into application startup and switching the active Room builder to SQLCipher.

## 17. Open decisions / implementation spikes required before coding

These are not to be silently assumed:

1. **Pinned Android API surface:** source-level inspection of the exact 4.15.0 tag confirms `SupportOpenHelperFactory`, `SupportHelper`, `SQLiteOpenHelper`, `SQLiteDatabase.execSQL(String, Object[])`, and `SQLiteDatabase.openDatabase(..., byte[] ...)`. Bound `String` and `byte[]` values are supported. The `SupportOpenHelperFactory` does not clear the supplied key buffer. Passphrase-mode ATTACH/export/DETACH/reopen still requires an Android instrumentation spike.
2. **Atomic replace primitive:** Android API 26+ exposes `Files.move(ATOMIC_MOVE)`, but its contract makes replacement of an existing target implementation-specific; do not rely on it for this existing live DB. Candidate: `android.system.Os.rename(temp, live)` in the same directory, followed by `Os.fsync` on the parent directory descriptor. Linux rename/fsync documentation supports the semantics, but the exact Android 15 private-filesystem behavior remains device-test required. If preflight or fsync fails, block promotion.
3. **Room staging migration:** Room 2.6.1 builder source/API supports a database name, `openHelperFactory`, and explicit migrations. Use a unique simple filename in the app database directory (not an arbitrary absolute path) so staging stays beside the live DB. Exact v1→v2 encrypted staging behavior remains instrumentation-test required.
4. **Snapshot sidecars:** confirm exact handling of WAL and rollback-journal snapshots on Android when all app DB handles are quiesced; include real-device fault tests.
5. **Data equivalence implementation:** choose and test the bounded-memory digest spool implementation, including duplicate multiplicity and large BLOB handling.
6. **Database metadata inventory:** capture all relevant PRAGMAs from actual source fixtures; specifically verify `user_version`, `application_id`, `auto_vacuum`, encoding, page size, and any custom collations/extensions.
7. **Backup retention policy:** confirm the app's no-backup storage capacity and cleanup failure policy. A retained plaintext backup must remain visible as `CLEANUP_PENDING`, never be described as fully encrypted at rest.

## 18. External technical references

- SQLCipher for Android repository and Room 2 integration: https://github.com/sqlcipher/sqlcipher-android
- SQLCipher API — `sqlcipher_export`, ATTACH, metadata behavior, cipher status and integrity checks: https://www.zetetic.net/sqlcipher/sqlcipher-api/
- SQLCipher 4.15.0 release notes: https://www.zetetic.net/blog/2026/04/28/sqlcipher-4.15.0-release/
- SQLCipher core changelog (4.15.0): https://github.com/sqlcipher/sqlcipher/blob/master/CHANGELOG.md

The implementation must re-check the exact pinned 4.15.0 behavior during the adapter spike. Newer documentation is explanatory context, not authority to change the pinned dependency.

---

**Current decision:** design candidate only; ADR-001 is ACCEPTED under canonical §57. The existing 32-byte SQLCipher passphrase mode is mandatory; Raw Key literal format and conversion are out of scope and superseded. No migration code, production database path change, application startup integration, schema change, or data deletion is authorized by this document.


## 19. Technical spike findings — 2026-11-02

These findings are source-level research and repository inspection, not runtime test results. No migration adapter or filesystem operation has been executed against user data.

### 19.1 Exact SQLCipher Android 4.15.0 API

Inspected the official `sqlcipher-android` tag `v4.15.0`, including `SupportOpenHelperFactory.java`, `SupportHelper.java`, `SQLiteOpenHelper.java`, and `SQLiteDatabase.java`.

Confirmed:
- `SupportOpenHelperFactory(byte[])` stores the exact caller-supplied array reference.
- `SupportHelper` passes that same reference into `SQLiteOpenHelper`.
- `SQLiteOpenHelper` stores it in `mPassword` and uses it when opening the database.
- `SupportHelper.close()` closes the helper/database but the inspected close path does not zero `mPassword`.
- `SQLiteDatabase.execSQL(String, Object[])` exists and supports `byte[]`, `String`, `Long`, and `Double` bind values.
- Byte-array database-open overloads exist.

**Status:** source API inspection PASS. Passphrase-mode ATTACH/export and runtime key-buffer lifecycle tests NOT RUN. The existing encrypted factory's successful-return path does not currently wipe its buffer.

### 19.2 Established passphrase-mode compatibility

The provider returns a 32-byte array that the existing `EncryptedAtlasExecutionDatabaseFactory` passes directly to `SupportOpenHelperFactory`. This is the accepted SQLCipher passphrase-mode contract for Atlas. Migration must preserve those exact input semantics: no Raw Key literal conversion, no implicit format switch, and no alternate key derivation path.

The ATTACH/export adapter must bind the same passphrase as a `byte[]` and prove that the exported encrypted database reopens through the existing `SupportOpenHelperFactory` with the same bytes. If the pinned API cannot demonstrate this behavior, the spike must report the incompatibility and stop; it must not silently change formats.

**Status:** architecture decision ACCEPTED; migration-specific ATTACH/export/reopen proof remains NOT RUN unless separately evidenced by a cited test.

### 19.3 Export SQL execution

The 4.15.0 `SQLiteDatabase` source provides bound `execSQL(String, Object[])`. The candidate statement is `ATTACH DATABASE ? AS encrypted KEY ?`, binding path and the existing 32-byte passphrase as values; key binding must preserve passphrase mode. The export is a `SELECT sqlcipher_export(...)` that returns a result; use a result-capable query API and close the cursor, then issue DETACH.

**Status:** source API supports bound parameters; end-to-end Android test NOT RUN.

### 19.4 Atomic replacement and durability

Android's `Files.move(..., ATOMIC_MOVE)` contract says replacement of an existing target is implementation-specific. Do not rely on it to replace the live database.

Android exposes `android.system.Os.rename` and `Os.fsync`. Linux `rename(2)` documents atomic replacement of an existing destination, while `fsync(2)` documents that directory metadata requires fsync on the directory descriptor. The proposed primitive is same-directory `Os.rename(temp, live)`, followed by parent-directory fsync. This is not device acceptance: the Android 15 filesystem must be tested for replacement behavior, directory open/fsync support, and interruption around rename and fsync.

**Status:** candidate primitive identified; target-filesystem proof NOT RUN.

### 19.5 Room staging

Room 2.6.1 exposes the builder pattern used by the application: database name, custom `SupportSQLiteOpenHelper.Factory`, and explicit migrations. The staging design will use a unique simple filename under the app database directory, rather than depend on arbitrary absolute-path interpretation.

**Status:** API surface confirmed; encrypted temporary-name open and v1→v2 staging migration NOT RUN.

### 19.6 Existing test coverage boundary

The existing `EncryptedAtlasExecutionDatabaseFactoryInstrumentedTest` verifies persistence/reopen with the same 32-byte array, wrong-key rejection, Keystore wrap/unwrap, and eight-provider concurrency. It does not by itself prove migration ATTACH/export/DETACH, encrypted staging, or the migration state machine. Its green result must not be interpreted as proof of those behaviors.

### 19.7 Updated spike status

| Spike | Status | Remaining proof |
| --- | --- | --- |
| Exact 4.15.0 API and bind surface | PARTIAL — source inspection complete | Instrumented ATTACH + export + DETACH |
| Passphrase-mode ATTACH/export binding | ACCEPTED FORMAT; SPIKE NOT RUN | Instrumented create/reopen/wrong-key and ATTACH/export/DETACH/reopen test |
| Key buffer ownership | SOURCE-LEVEL PASS | Runtime owner/wipe lifecycle test |
| Atomic replacement + directory fsync | CANDIDATE IDENTIFIED | Android 15 target-filesystem/device test |
| Room temporary staging | API SURFACE CONFIRMED | Encrypted v1→v2 instrumentation test |
| WAL/rollback-journal snapshot | NOT RUN | Quiesced-source and crash tests |
| Exact row-multiset verifier | NOT RUN | Large BLOB, duplicates, bounded-memory tests |
| Actual source metadata inventory | NOT RUN | Fixture/production PRAGMA inventory |
| noBackupFilesDir capacity and cleanup | NOT RUN | Device capacity and cleanup-failure tests |

### 19.8 ADR gate

Proposed decision record: [ADR-001 — SQLCipher-backed Room persistence and recoverable SQLite migration](adr/ADR-001-sqlcipher-room-migration.md).

ADR-001 is **ACCEPTED** by explicit user approval on 2026-11-02. This acceptance satisfies the architecture decision gate under canonical §57 for the scope stated in ADR-001. It does not waive the technical verification checklist or authorize application integration, active database path changes, destructive migration, or plaintext-source deletion. Proceed with isolated technical spikes; the standalone engine remains gated on their results and its full Definition of Done. All constraints against changing `AtlasPrototypeApplication`, the active database path, or deleting plaintext data remain in force.


## 20. Historical key-format review — superseded, 2026-11-02

This section preserves the decision history. Earlier text in this document proposed a Raw Key representation for export and then introduced a compatibility gate. Those proposals are superseded by the accepted decision in §21 and the subsequent project handoff checkpoint.

Raw Key literal format (`x'<64 hex digits>'`) is out of scope and must not be proposed or tested. Atlas must preserve the existing 32-byte passphrase-mode input directly to `SupportOpenHelperFactory`. No implicit or explicit format conversion is authorized.

The historical gate's request for a separate Raw Key test is also superseded; do not execute it. The relevant remaining proof is exclusively passphrase-mode migration behavior: bound ATTACH/export/DETACH and reopen with the same 32-byte array, along with independent validation of key-buffer ownership, staging, recovery, and artifact inventory. This historical note does not authorize modifying the active factory or database.

## 21. Key-format decision resolution — 2026-11-02

Further inspection of the exact SQLCipher Android 4.15.0 source (`SQLiteConnection.java`) confirms that the configured `byte[]` is passed to native `nativeKey(connectionPtr, password)`. The current Room factory and existing reopen tests use this passphrase-mode API. The accepted integration decision is therefore to preserve the existing 32-byte byte-array passphrase semantics in both Room and migration; do not convert to another key representation.

The migration ATTACH operation must bind the same passphrase as a `byte[]` value, not interpolate it or convert it. The pinned Android instrumentation spike must prove that `ATTACH DATABASE ? AS encrypted KEY ?` with a `byte[]` key binding exports a database that reopens through the existing `SupportOpenHelperFactory` using the same bytes. Until that test passes, ATTACH/export remains NOT RUN and the factory must not be changed.

This resolves the key-format decision. The remaining technical work is to prove migration-specific ATTACH/export/DETACH/reopen using that same 32-byte passphrase, inspect key-buffer lifecycle, inventory relevant artifacts, and validate Room staging and recovery. It does not authorize wiring encryption into the active database or modifying database files.


## 19. Current D1 schema reconciliation — 2026-11-08

This section supersedes any remaining historical reference in this document that treats the Execution source as Room v2 or assumes an `execution_events` table.

### 19.1 Authoritative source baseline

- Repository: `operaboys/Atlas-Prototype`
- Branch: `observability/phase-d1-dispatcher`
- Exact source commit: `ce325065338e41dca281848952619207b1c75562`
- Active database filename: `atlas-executions.db`
- Active opener: ordinary `Room.databaseBuilder(...).build()` in `AtlasPrototypeApplication`
- Room database: `AtlasExecutionDatabase`, version **1**
- Checked-in schema file: `app/schemas/org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase/1.json`
- Room identity hash: `73b9b7d5b672e4b2665a7fb72e3b23b9`
- Persisted tables: `directory_executions` only
- Entity column count: 14; primary key: `executionId`
- Declared indexes, foreign keys, and views: none
- Room setup metadata: `room_master_table`, ID 42, with the identity hash above

The exact field list and nullability are recorded in §2.1 and the checked-in schema JSON. Migration Engine validation must compare against this schema, not a remembered or historical database design.

### 19.2 Separate Journal database — do not merge the baselines

The Journal is a separate physical Room database and is not the source or target schema for the Execution DB encryption migration.

- Current Kotlin class: `ExecutionJournalDatabase`, Room version 2.
- Current v2 entity/table: `observability_journal_events`, primary key `eventId`, unique index `(streamType, streamId, sequence)`, and secondary index `actionId`.
- Checked-in Journal schema history on the active D1 branch: only `1.json`, describing `observability_execution_events` with identity hash `895f0daa700e841b094052e9d18e7918`.
- The source migration `MIGRATION_1_2` copies event rows into the v2 table and drops the old v1 table. This is Journal schema evolution, not Execution DB migration.
- G2 Domain Tests run #57 succeeded on the exact D1 source commit and uploaded artifact `room-schema-v1`, artifact ID `13591977378`; the artifact contains the generated schema output. It is evidence from that run, not a committed schema-history file. Review and commit the exact generated Journal v2 baseline before any Journal production wiring.

### 19.3 Consequences for Migration Engine scope and tests

1. The standalone Execution migration source is the current plaintext Room v1 database described above. It must preserve every `directory_executions` row and the source Room metadata exactly through raw encryption export.
2. Do not expect, synthesize, or migrate an `execution_events` table in the Execution DB. The prior v2 fixture language in the historical draft is superseded.
3. Do not apply Journal's v1→v2 migration to the Execution DB. Journal migration validation belongs to its own isolated encrypted-staging and promotion gate.
4. Room schema migration and raw SQLCipher export remain distinct operations. The export preserves the source Execution Room v1 schema; no Room version bump is implied by encryption.
5. Before implementation, capture the actual source DB PRAGMA inventory and schema objects from a disposable v1 fixture. The checked-in Room JSON is authoritative for Room's declared schema, but does not by itself prove runtime PRAGMA values, SQLite metadata, sidecar state, or actual user DB contents.
6. The current schema baseline reconciliation is documentation/source inspection only. It does not prove source snapshot, SQLCipher ATTACH/export, row-multiset equivalence, atomic promotion, crash recovery, or real-device acceptance.

### 19.4 Status

**SCHEMA BASELINE RECONCILED — DESIGN DOCUMENT ONLY.** The active Execution DB remains plaintext Room v1. The at-rest protection gate remains NOT PASSED. No production database switch, SQLCipher wiring, schema change, migration execution, plaintext cleanup, Outbox implementation, workflow change, PR merge, or user-data operation is authorized by this reconciliation.
