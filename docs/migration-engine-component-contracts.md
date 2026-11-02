# Standalone Migration Engine — Component Contracts (Draft)

**Status:** Contract proposal for review; not implementation
**Date:** 2026-11-03
**Target package:** `org.atlas.prototype.infrastructure.persistence.migration`
**Parent design:** [Migration Engine Architecture & Recovery Protocol](migration-engine-architecture-recovery-protocol.md)
**ADR:** [ADR-001 — SQLCipher-backed Room persistence and recoverable SQLite migration](adr/ADR-001-sqlcipher-room-migration.md)

## 1. Purpose and boundaries

This document converts the architecture candidate into component-level contracts so implementation can be reviewed in small, testable units.

It does not authorize implementation, application wiring, active database access, bootstrap changes, schema changes, migration execution, or deletion of any database artifact. No class or interface in this document is claimed to exist in the repository.

The engine remains a standalone infrastructure component. It must not be referenced by `AtlasPrototypeApplication`, the active Room builder, repositories, or startup recovery in this stage.

## 2. Design rules

1. **Fail closed:** unknown, contradictory, corrupt, or unverifiable state returns a bounded `BLOCKED` outcome and preserves all candidate files.
2. **Journal before side effect:** persist and durably flush the intent/state transition before each non-idempotent filesystem operation. After restart, inspect actual artifacts; never trust the journal alone.
3. **One exclusive owner:** a migration run holds both process and OS-level exclusivity from initial inventory through final recovery/cleanup decision.
4. **Source remains authoritative:** until final encrypted-path verification, the original plaintext source and verified recovery snapshot remain recoverable.
5. **No secrets in persistence/diagnostics:** journal, manifests, logs, and result types contain no passphrase bytes, wrapped secret, IV, SQL bind values, or row contents.
6. **Passphrase mode is fixed:** obtain the provider's existing 32-byte array and pass it directly to SQLCipher's `SupportOpenHelperFactory`; ATTACH binds the same array as `byte[]`. No conversion, alternate key mode, or second key derivation.
7. **Ownership is explicit:** every opened database/helper, cursor, file descriptor, lock, temporary file, and mutable key buffer has one documented owner and deterministic close/cleanup behavior.
8. **No hidden application lifecycle dependency:** the standalone engine accepts explicit paths/dependencies and does not reach into `Application`, global singletons, or the active Room database.

## 3. Public engine contract

Illustrative Kotlin shape:

```kotlin
interface DatabaseMigrationEngine {
    fun inspectAndRecover(): MigrationRecoveryReport
    fun migrate(): DatabaseMigrationResult
}
```

Both operations must acquire the same exclusive lock and perform a fresh read-only artifact inventory before deciding what to do.

- `inspectAndRecover()` may continue or restore a previously journaled run only when the recovery policy can prove the action safe. It must not start a new migration from a clean state.
- `migrate()` may start a new run only from a clean, supported source state. If an interrupted run exists, it delegates to recovery first and may continue only if the resulting state explicitly permits it.
- Neither method may silently initialize a missing passphrase if encrypted migration artifacts or key metadata indicate a prior key may exist.
- Neither method may be called by the application in this implementation stage.

The externally visible result is a sealed, bounded result. It contains outcome, migration run ID, final phase, and bounded diagnostic code only; never paths containing private data, SQL, rows, or secrets.

Required outcomes remain those in the architecture: `NOT_REQUIRED`, `MIGRATED`, `MIGRATED_BACKUP_RETAINED`, `RECOVERED`, `BLOCKED`, `FAILED_SOURCE_PRESERVED`, and `RESTORED_FROM_BACKUP`. Add no generic success state that can be returned merely because an output file exists.

## 4. Component contracts

### 4.1 MigrationLock

**Responsibility:** establish single-run ownership across threads and processes.

Illustrative contract:

```kotlin
interface MigrationLock {
    fun acquire(runId: MigrationRunId): MigrationLockLease
}

interface MigrationLockLease : AutoCloseable {
    val runId: MigrationRunId
}
```

Requirements:
- Acquisition is bounded/non-blocking or has an explicit timeout; lock contention maps to `LOCK_UNAVAILABLE`.
- Implementation combines an in-process mutex with an OS-level exclusive lock on the lock file.
- The lease owns both lock layers. Closing it releases both exactly once.
- A stale lock file is not itself proof of an active lock; OS lock acquisition is authoritative.
- The lease is held across inspection, recovery, migration, promotion, and cleanup decision. It must not be released between critical steps.
- No automatic lock stealing or PID-only stale-lock deletion.

**Tests:** two threads, two engine instances, and (where feasible) two processes; contention, exception, cancellation, and double-close behavior.

### 4.2 MigrationJournalStore

**Responsibility:** persist the durable migration state and evidence needed for recovery.

Illustrative contract:

```kotlin
interface MigrationJournalStore {
    fun read(): JournalReadResult
    fun write(record: MigrationJournalRecord)
    fun clearAfterVerifiedCleanup(runId: MigrationRunId)
}
```

`JournalReadResult` distinguishes `Missing`, `Valid(record)`, and `Corrupt(reasonCode)`. Corrupt is never treated as missing.

The versioned record contains:
- format version and run ID;
- state and last completed durable transition;
- source identity and source/recovery manifests;
- working-copy identity;
- encrypted temporary filename and validated fingerprint, when available;
- passphrase metadata identity only;
- pinned SQLCipher and Room schema versions;
- timestamp and bounded failure/retry classification.

Durability requirements:
- Write using Android `AtomicFile` or a proven equivalent: write temp, flush file contents, atomically replace journal, flush parent directory where required.
- A journal transition is durable before its associated side effect begins.
- Reject unsupported future format versions without rewriting them.
- Never serialize arbitrary exception messages or user-derived strings.
- Clear only after all engine-owned plaintext artifacts are accounted for and cleanup is durably confirmed. If cleanup fails, retain a valid `CLEANUP_PENDING` record.

**Tests:** torn/corrupt records, unknown version, interrupted writes, replacement failures, ordering around side effects, no secret leakage, and idempotent repeated reads/writes.

### 4.3 MigrationFileOps

**Responsibility:** provide the narrow filesystem primitives used by other components. It must not decide migration policy.

Illustrative contract:

```kotlin
interface MigrationFileOps {
    fun inventory(layout: MigrationFileLayout): ArtifactInventory
    fun copyAndSync(source: File, destination: File): FileFingerprint
    fun fingerprint(file: File): FileFingerprint
    fun syncFile(file: File)
    fun syncDirectory(directory: File)
    fun atomicReplaceSameDirectory(source: File, target: File)
    fun moveToQuarantine(source: File, quarantine: File)
    fun deleteOwned(file: File)
}
```

Requirements:
- Only operate inside the explicitly supplied app-private migration layout; reject path traversal, unexpected canonical paths, and symlink surprises.
- Fingerprints include regular-file type, byte length, and SHA-256. A missing file is represented explicitly, not as an empty-file hash.
- Copy operations verify source and destination lengths/hashes and flush file contents before returning.
- Same-directory atomic replacement is a capability that must fail explicitly if the platform cannot guarantee the required behavior. No copy-overwrite fallback.
- Directory sync is explicit after critical create, rename, quarantine, and delete operations.
- Unknown files are reported in inventory and preserved. They are never deleted as cleanup.
- Quarantine operations preserve enough identity to map each original sidecar to exactly one live or quarantined location.

**Tests:** disk-full, permission denied, short copy, hash mismatch, symlink/path escape, atomic replace unsupported, directory fsync failure, and crash after each individual operation.

### 4.4 SourceSnapshotter

**Responsibility:** create an immutable, verified recovery snapshot and a separate disposable working copy from a quiescent plaintext source.

Illustrative contract:

```kotlin
interface SourceSnapshotter {
    fun capture(source: SourceDatabaseSet, runId: MigrationRunId): VerifiedSnapshot
    fun createWorkingCopy(snapshot: VerifiedSnapshot, runId: MigrationRunId): WorkingSnapshot
}
```

Requirements:
- Caller must already hold the migration lock and a future application-level database access barrier. A file lock alone is not proof that Room has closed its connections.
- Capture main DB and relevant WAL/rollback-journal files as one source set while quiescent. SHM is coordination state and is not treated as authoritative data.
- Record a manifest of relative artifact names, lengths, and SHA-256 values; flush copies and verify them by rereading.
- Recheck the live source file-set fingerprint after copying. Any difference invalidates the capture and blocks continuation until a new quiesced capture is made.
- Recovery snapshot is immutable. Export/recovery processing uses a distinct working copy.
- SQLite recovery/checkpoint operations are allowed only on the working copy, never on the live source or immutable recovery snapshot.
- Capacity preflight must include snapshot, working copy, encrypted output, Room/WAL overhead, and digest spool before any live-source mutation.

**Tests:** WAL with committed uncheckpointed rows, rollback journal, missing/unknown sidecars, source mutation during copy, interrupted copy, insufficient capacity, and snapshot immutability.

### 4.5 SqlCipherExportAdapter

**Responsibility:** export the working plaintext snapshot into a distinct encrypted temporary database using the pinned SQLCipher Android 4.15.0 API.

Illustrative contract:

```kotlin
interface SqlCipherExportAdapter {
    fun export(
        source: WorkingSnapshot,
        encryptedTarget: EncryptedTempTarget,
        passphrase: MigrationPassphrase
    ): ExportArtifact
}
```

Requirements:
- Input is a disposable working snapshot; never the live source path.
- Passphrase is the existing provider-owned 32-byte array. The same bytes are passed directly to `SupportOpenHelperFactory` and bound as `byte[]` for ATTACH. Do not stringify, transform, hex-encode, derive, or otherwise convert them.
- The passphrase owner retains the array until all lazily opened SQLCipher/Room helpers and database handles are closed. Only then may that owner zero the mutable buffer in `finally`.
- Bind ATTACH path and passphrase as parameters; never interpolate them into SQL.
- Execute `sqlcipher_export` through a result-capable query API, close its cursor, DETACH, then close all database handles even on failure.
- Preserve the source metadata explicitly where `sqlcipher_export` does not copy it, including `user_version`, `application_id`, and non-default `auto_vacuum` as established by the source inventory.
- Adapter returns only a target artifact identity/fingerprint and bounded status; no passphrase or SQL values.
- Adapter does not promote, rename over the live source, or delete any source/snapshot file.

**Tests:** existing passphrase ATTACH/export/reopen compatibility remains the baseline. Add failures at ATTACH, export query, cursor close, DETACH, helper open, and helper close; assert all handles close and owned buffers are zeroed only after close.

### 4.6 DatabaseEquivalenceVerifier

**Responsibility:** compare source working snapshot and encrypted export before Room staging.

Illustrative contract:

```kotlin
interface DatabaseEquivalenceVerifier {
    fun verify(source: WorkingSnapshot, encrypted: EncryptedArtifact): EquivalenceReport
}
```

Requirements:
- Compare schema objects and SQL definitions, table/column structure, relevant metadata/PRAGMAs, index definitions, foreign keys, and sequence state where present.
- Compare exact row multisets, not just row counts or XOR/sum aggregates.
- Canonical row encoding includes column count/order, SQLite storage class, and length-prefixed bytes for NULL/integer/real/text/BLOB values.
- Preserve duplicate multiplicity. Digest spool is bounded-memory and stored only in app-private no-backup storage.
- Report mismatch by bounded category/table label only; never include row contents or execution IDs in diagnostics.
- No promotion decision is made by this verifier alone.

**Tests:** duplicates, NULL, empty values, embedded NUL, Unicode, integer/real storage classes, large BLOBs, schema differences, metadata differences, and bounded-memory behavior.

### 4.7 EncryptedDatabaseVerifier

**Responsibility:** prove that the temporary output is readable and internally valid as SQLCipher, not merely that a file exists.

Illustrative contract:

```kotlin
interface EncryptedDatabaseVerifier {
    fun verify(target: EncryptedArtifact, passphrase: MigrationPassphrase): CipherVerificationReport
}
```

Requirements:
- Open a fresh handle using the existing 32-byte passphrase mode.
- Verify cipher status, cipher page integrity, SQLite integrity, foreign-key integrity, expected schema readability, and absence of the plaintext SQLite header sentinel.
- Wrong passphrase must fail closed.
- Close every handle before returning.
- Do not mutate or promote the target.

**Tests:** wrong key, truncated/corrupt ciphertext, wrong cipher settings, failed integrity check, failed close, and successful reopen from a fresh handle.

### 4.8 RoomStagingValidator

**Responsibility:** validate the encrypted output through the current Room model and explicit migrations on a disposable filename.

Illustrative contract:

```kotlin
interface RoomStagingValidator {
    fun validate(target: EncryptedArtifact, passphrase: MigrationPassphrase): RoomStagingReport
}
```

Requirements:
- Use the existing `AtlasExecutionDatabase` entities, SQLCipher factory, and registered Room migrations.
- Use a unique staging filename; never `atlas-executions.db`.
- Validate schema and supported Room migration path, then perform semantic repository reads for fixture records.
- Close Room fully and ensure staging sidecars are in the expected sealed state before final fingerprinting.
- Must not access `AtlasPrototypeApplication.executionDatabase`, repositories attached to the live DB, or startup recovery.

**Tests:** schema v1 and v2 fixtures, existing row preservation, v1→v2 Room migration, wrong passphrase, staging sidecar closure, and failure cleanup.

### 4.9 MigrationRecoveryPolicy

**Responsibility:** pure decision function that maps durable journal state plus observed artifact inventory into one safe next action.

Illustrative contract:

```kotlin
interface MigrationRecoveryPolicy {
    fun decide(
        journal: JournalReadResult,
        inventory: ArtifactInventory
    ): RecoveryDecision
}
```

Requirements:
- No filesystem, SQLCipher, Room, logging, or journal writes inside the policy.
- Same inputs always produce the same decision.
- Every decision states required evidence and the exact permitted next action.
- Any fingerprint mismatch, unknown artifact, corrupt journal, missing verified backup, wrong key, or contradictory state returns `BLOCKED`.
- Never infer success from journal state alone or file existence alone.
- Cleanup-pending recovery retries cleanup only; it never re-exports or automatically rolls back a verified encrypted database.

**Tests:** complete architecture recovery table, every journal/artifact combination, contradictory states, idempotence, and property-based invariant checks.

## 5. Orchestration and dependency direction

The coordinator is the only component allowed to sequence these operations:

```text
DatabaseMigrationEngine
  ├── MigrationLock
  ├── MigrationJournalStore
  ├── MigrationFileOps
  ├── SourceSnapshotter
  ├── SqlCipherExportAdapter
  ├── DatabaseEquivalenceVerifier
  ├── EncryptedDatabaseVerifier
  ├── RoomStagingValidator
  └── MigrationRecoveryPolicy
```

Rules:
- `MigrationRecoveryPolicy` is pure and has no dependencies.
- `MigrationJournalStore` and `MigrationFileOps` are low-level infrastructure.
- `SourceSnapshotter` depends on file operations, not on Room or SQLCipher.
- `SqlCipherExportAdapter` depends on SQLCipher and explicit file layout, not on the coordinator's state machine.
- Verifiers depend on read-only database access and file operations; they cannot promote or delete.
- `RoomStagingValidator` is the only component that knows the Room model/migrations.
- Only the coordinator may request promotion/cleanup, and only after all recorded gates pass.
- No component calls back into `AtlasPrototypeApplication` or the active Room database.

## 6. Promotion boundary

The architecture currently groups promotion primitives under `MigrationFileOps`. The contract keeps the atomic rename primitive low-level, but the coordinator owns the transaction sequence:

1. persist `PROMOTION_INTENT`;
2. revalidate source and backup manifests;
3. quarantine live sidecars one at a time, journaling each observed placement;
4. perform same-directory atomic replacement;
5. sync parent directory;
6. persist `PROMOTED`;
7. verify the encrypted database at the final source path;
8. if verification fails, persist `RESTORE_INTENT` and restore from the verified snapshot.

A later implementation review may extract a dedicated `PromotionCoordinator` if this orchestration becomes too large. Do not add it pre-emptively unless tests or complexity justify it.

## 7. Open decisions before implementation

These points must be resolved in contract review; this document does not silently choose an implementation:

1. **Application database access barrier:** no such migration barrier is present in the inspected current application code. It is required for eventual application integration, but remains out of scope now. Standalone tests must inject a fake gate and prove the engine refuses to run without an acquired lease.
2. **Passphrase lease shape:** decide whether the engine receives a provider-created `ByteArray` wrapped in an explicit owner/lease or receives a narrow provider callback. In either case, the exact same 32-byte array must reach `SupportOpenHelperFactory` and ATTACH; its owner must outlive lazy helper use and zero it only after all handles close.
3. **Journal atomicity primitive:** confirm Android `AtomicFile` guarantees needed for file and directory durability on API 26+; if insufficient, specify a tested wrapper.
4. **Snapshot consistency with WAL/rollback journal:** specify supported sidecar combinations and exact copy order before implementing snapshot logic.
5. **Metadata preservation inventory:** derive the explicit allowlist from actual source fixtures and the pinned SQLCipher version, not assumptions.
6. **Bounded-memory verifier format:** select spool record encoding, sort strategy, maximum memory, disk reserve, and cleanup behavior.
7. **Error taxonomy:** map low-level exceptions to stable bounded diagnostic codes without storing raw exception messages.
8. **Cancellation contract:** cancellation may stop safely before promotion; once promotion intent begins, the critical section must run to a verified final or restored state.

## 8. Implementation order after contract approval

1. Pure models and `MigrationRecoveryPolicy` tests.
2. `MigrationJournalStore` serialization and atomic-write tests.
3. `MigrationLock` and `MigrationFileOps` contract/fault-injection tests.
4. `SourceSnapshotter` fixture tests.
5. SQLCipher export adapter using the verified 32-byte passphrase mode.
6. Equivalence, cipher, and Room staging validators.
7. Coordinator state machine and complete crash-recovery matrix.
8. Android 15 filesystem/device acceptance.

No CI workflow trigger changes are implied. Use the repository's existing manual workflow approach when a test run is explicitly approved.

## 9. Explicit non-goals

- No active database open, close, rename, copy, or mutation.
- No change to `AtlasPrototypeApplication`, its lazy plaintext Room builder, startup recovery, repositories, schema, bootstrap, or migration wiring.
- No SQLCipher factory integration into the active app database.
- No passphrase format conversion or Raw Key mode.
- No plaintext cleanup or user-data deletion.
- No workflow trigger changes, PR creation, merge, or rebase.
- No claim that any contract is implemented or tested by this document.
