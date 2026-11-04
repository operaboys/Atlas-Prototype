# Standalone Migration Engine — Component Contracts (Draft)

**Status:** Partially implemented — MigrationJournalStore, MigrationLock, SourceQuiescenceGate, MigrationFileOps, SourceSnapshotter, and MigrationPassphraseLease have committed JVM CI evidence (run #16: 71 tests, 0 failures/errors/skips). SqlCipherExportAdapter and the remaining migration pipeline are not implemented. Android directory-fsync behavior and device filesystem acceptance remain pending.
**Date:** 2026-11-03
**Target package:** `org.atlas.prototype.infrastructure.persistence.migration`
**Parent design:** [Migration Engine Architecture & Recovery Protocol](migration-engine-architecture-recovery-protocol.md)
**ADR:** [ADR-001 — SQLCipher-backed Room persistence and recoverable SQLite migration](adr/ADR-001-sqlcipher-room-migration.md)

## 1. Purpose and boundaries

This document converts the architecture candidate into component-level contracts so implementation can be reviewed in small, testable units.

Implementation status (2026-11-04): standalone code exists for `MigrationJournalStore`, `MigrationLock`, `SourceQuiescenceGate`, `MigrationFileOps`, `SourceSnapshotter`, and `MigrationPassphraseLease`. Manual CI run #16 on `migration-engine/source-snapshotter` passed 71 JVM tests (0 failures, 0 errors, 0 skipped), including all five focused `MigrationPassphraseLeaseTest` cases. Android directory-fsync behavior and device filesystem acceptance remain pending. All other components remain contracts/proposals unless explicitly marked otherwise. This does not authorize application wiring, active database access, bootstrap changes, schema changes, migration execution, or deletion of any database artifact.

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
    fun inspectAndRecover(
        cancellation: MigrationCancellationToken,
        quiescence: SourceQuiescenceLease
    ): MigrationRecoveryReport

    fun migrate(
        cancellation: MigrationCancellationToken,
        quiescence: SourceQuiescenceLease
    ): DatabaseMigrationResult
}

interface SourceQuiescenceGate {
    fun acquireAccess(timeoutMillis: Long): SourceDatabaseAccessLease
    fun acquire(timeoutMillis: Long): SourceQuiescenceLease
}

interface SourceDatabaseAccessLease : AutoCloseable
interface SourceQuiescenceLease : AutoCloseable

enum class SourceQuiescenceFailureCode {
    TIMEOUT, INTERRUPTED, REENTRANT_ACQUISITION
}

interface MigrationPassphraseLease : AutoCloseable {
    val bytes: ByteArray // exactly 32 bytes; owned and zeroed by this lease on close
}

interface MigrationCancellationToken {
    fun isCancellationRequested(): Boolean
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

Implemented standalone contract:

```kotlin
interface MigrationLock {
    fun acquire(runId: String, timeoutMillis: Long): MigrationLockLease
}

interface MigrationLockLease : AutoCloseable {
    val runId: String
}
```

Implementation: `FileSystemMigrationLock` in `MigrationLock.kt`. It uses a path-keyed in-process fair semaphore plus `FileChannel.tryLock()` for the OS-level exclusive lock. One timeout budget bounds both acquisition layers. The lease owns the semaphore, file lock, and channel; idempotent `close()` releases all three even if one release operation fails. The semaphore is transferable, so a lease may be closed by a different thread.

Requirements and boundaries:
- Contention and interrupted acquisition map to `LOCK_UNAVAILABLE`; filesystem/open/release errors map to `IO_FAILURE`.
- The parent directory must already exist and be app-private at eventual integration. The component does not create directories, delete stale lock files, or record PIDs.
- A stale lock file is not itself proof of an active lock; OS lock acquisition is authoritative.
- The lease must be held across inspection, recovery, migration, promotion, and cleanup decision. It must not be released between critical steps.
- No automatic lock stealing or PID-only stale-lock deletion.
- This lock does not prove that Room connections or transactions are closed. A separate mandatory `SourceQuiescenceGate` remains required before source snapshotting; no production gate or Application/database integration is implemented here.

**Current JVM test coverage:** separate lock instances contending on the same file, two-thread contention, stale-file behavior, bounded timeout, failed-contender recovery, idempotent close, cross-thread lease close, and input validation. **Not yet tested:** separate-process contention and Android device/filesystem behavior. These remain explicit validation gates, not assumed outcomes.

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
- Use the selected durable write protocol in §7: same-directory temp file, file-descriptor sync, `Os.rename`, then parent-directory `Os.fsync`.
- A journal transition is durable before its associated side effect begins.
- Reject unsupported future format versions without rewriting them.
- Never serialize arbitrary exception messages or user-derived strings.
- Clear only after all engine-owned plaintext artifacts are accounted for and cleanup is durably confirmed. If cleanup fails, retain a valid `CLEANUP_PENDING` record.
- Journal unlink is followed by parent-directory sync. If unlink succeeds but that sync fails, restore the same valid `CLEANED` record using the complete temp-write/file-sync/rename/directory-sync protocol before propagating the failure. If restoration cannot be durably confirmed, fail closed and require fresh journal/artifact inventory; never report the journal as cleared.

**Tests:** torn/corrupt records, unknown version, interrupted writes, replacement failures, ordering around side effects, no secret leakage, and idempotent repeated reads/writes.

### 4.3 MigrationFileOps

**Responsibility:** provide the narrow filesystem primitives used by other components. It must not decide migration policy.

The implemented first slice is deliberately read-only:

```kotlin
interface MigrationFileOps {
    fun inventory(layout: MigrationFileLayout): ArtifactInventory
    fun fingerprint(file: File): FileFingerprint
}
```

`MigrationFileLayout` supplies an explicit root and a path for every known artifact kind except `UNKNOWN`. The current implementation accepts direct-child artifact paths only; it does not guess filenames or create directories/files.

Current behavior:
- Reject a missing/non-directory/symlink root, incomplete artifact maps, duplicate artifact names, and paths that escape the supplied root.
- Inspect the source main file, WAL, rollback journal, and every other explicitly mapped artifact without following symlinks.
- Record each known artifact as `PRESENT`, `ABSENT`, or `UNKNOWN`. Unreadable, changing, symlinked, or non-regular artifacts are `UNKNOWN`, never silently treated as absent.
- Any unexpected root entry sets `unknownArtifacts` and the `UNKNOWN` artifact marker; the entry is preserved.
- For regular files, record file type, byte length, and SHA-256. Source classification uses the SQLite header only: a matching header is `SUPPORTED_PLAINTEXT`; a non-matching header is `ENCRYPTED_OR_UNRECOGNIZED`. This is not a full SQLite integrity check.
- `keyMetadata` remains `UNKNOWN` in this low-level component. Key metadata must be supplied by its separate owner; this inspector does not read or create keys and does not make recovery-policy decisions.
- The configured root is an explicit inspection boundary. These checks are read-only observations, not a substitute for the source-quiescence lease or an atomic snapshot; callers must re-inventory under the required ownership gate before later work.

The following operations remain part of the broader target contract but are **not implemented in this first slice**: `copyAndSync`, `syncFile`, `syncDirectory`, `atomicReplaceSameDirectory`, `moveToQuarantine`, and `deleteOwned`. When added, they must remain confined to the explicit layout. Copy operations must verify source and destination lengths/hashes and flush file contents before returning. Same-directory atomic replacement must fail explicitly if unsupported; no copy-overwrite fallback. Directory sync is explicit after every critical rename/unlink. Unknown files are preserved. Quarantine operations preserve enough identity to map each original sidecar to exactly one live or quarantined location.

**Current tests:** source/main/WAL/journal presence, explicit absence, SHA-256/length/type, unknown root entries, symlink rejection, path traversal, incomplete layouts, and non-SQLite source classification. **Future fault-injection tests:** disk-full, permission denied, short copy, hash mismatch, atomic replace unsupported, directory fsync failure, and crash after each individual mutation.
### 4.4 SourceSnapshotter

**Responsibility:** create an immutable, verified recovery snapshot and a separate disposable working copy from a quiescent plaintext source.

**Implementation status (2026-11-04):** an isolated FileSystemSourceSnapshotter slice is committed in SourceSnapshotter.kt; focused JVM tests are committed in SourceSnapshotterTest.kt. CI run #14 passed 66 JVM tests, including 5 SourceSnapshotter tests. Android directory-fsync behavior and device filesystem acceptance remain pending. It accepts an explicit source file set and explicit snapshot/working-copy parent directories. It copies the main database plus at most one of WAL or rollback journal, deliberately excludes SHM, rejects unknown sidecars and ambiguous WAL+journal coexistence, flushes copied files, verifies SHA-256/length manifests, and rechecks the live source set after capture. It creates a separate working copy from a revalidated snapshot. The API requires a SourceQuiescenceLease; the caller retains and must hold that lease for the full operation.

The first implementation intentionally exposes no delete, rename, promotion, checkpoint, SQLite open, or live-application integration. Failed/partial output is preserved for later inventory rather than automatically cleaned. Android directory-fsync behavior and device filesystem acceptance remain unverified until dedicated tests.

Illustrative contract:

```kotlin
interface SourceSnapshotter {
    fun capture(
        source: SourceDatabaseSet,
        runId: MigrationRunId,
        quiescence: SourceQuiescenceLease
    ): VerifiedSnapshot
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

#### Shared prerequisite: MigrationPassphraseLease

**Implementation status (2026-11-04):** `MigrationPassphraseLease.kt` is committed on `migration-engine/source-snapshotter`; its five focused JVM tests passed in manual CI run #16 (71 total tests, 0 failures/errors/skips).

- `MigrationPassphraseLease.acquire(provider)` takes ownership of the exact 32-byte array returned by `DatabasePassphraseProvider`. It does not copy, stringify, transform, derive, or convert the bytes.
- The `bytes` accessor returns that same array while the lease is open. Access after close is rejected.
- `close()` is idempotent and zeroes the original array in place. Invalid-length input is zeroed before rejection.
- The migration coordinator owns the lease lifetime. It must close every SQLCipher and Room handle that may retain the array before calling `close()`. The lease cannot make an already-borrowed array safe after close; ordering remains a coordinator invariant.
- This component is not wired into the active Room factory or application database. The existing factory's helper-level zeroization remains a separate spike implementation and must not become a competing owner when the migration coordinator is integrated.

**Focused tests:** exact array identity/no copy, in-place zeroization, idempotent close, access-after-close rejection, and invalid-length buffer clearing. All five passed in manual CI run [#16](https://github.com/operaboys/Atlas-Prototype/actions/runs/41897337411); the seven selected suites totalled 71 tests with 0 failures, 0 errors, and 0 skipped. Run #15's shell-continuation defect was corrected in commit `6365f484cc710e614a127cca91aa536490b70042` and the corrected selector was validated in run #16.

**Responsibility:** export a validated, disposable plaintext working copy into a distinct encrypted temporary database using the pinned SQLCipher Android 4.15.0 API. This component is not the migration coordinator and has no authority over promotion or cleanup.

Illustrative contract:

```kotlin
interface SqlCipherExportAdapter {
    fun export(
        source: WorkingSnapshot,
        encryptedTarget: EncryptedTempTarget,
        passphrase: MigrationPassphraseLease
    ): ExportArtifact
}
```

The following contract is now implemented by the isolated `SqlCipherExportAdapter`; CI validation is pending:

- The only input database is `WorkingSnapshot.mainDatabase` plus its supported working-copy sidecars. Never accept the live source path or immutable recovery snapshot. The caller must already have completed SQLite recovery, integrity/metadata inspection, and closed/sealed the working copy before export.
- The target is an explicit, unique, app-private temporary path on the intended target filesystem. Its parent must already exist. The adapter creates the empty target with exclusive create semantics before ATTACH; the SQLCipher 4.15.0 spike observed that ATTACH against a not-yet-created target failed with ENOENT. Existing targets must never be overwritten.
- Open the plaintext working copy through SQLCipher 4.15.0 with the plaintext/null-key overload. Bind both ATTACH values using `ATTACH DATABASE ? AS encrypted KEY ?`; the path is a bound string and the exact `passphrase.bytes` array is bound as `byte[]`. Do not stringify, transform, copy, hex-encode, derive, or otherwise convert the 32-byte array. The existing passphrase-mode decision is fixed; Raw Key syntax is out of scope.
- Execute `SELECT sqlcipher_export('encrypted')` through a result-capable query API. Require the result cursor to produce its result row, but do not require its value to be non-null. Close the cursor before DETACH.
- Resource order is strict: open source handle → ATTACH → execute export → close export cursor → DETACH → close source handle → inspect/fingerprint the closed output. If ATTACH succeeded, every later failure path must still attempt DETACH; source close must be attempted regardless. Do not fingerprint or report OUTPUT_READY if DETACH or source close failed.
- The adapter does not close or zero `MigrationPassphraseLease`. The coordinator owns the lease across export, encrypted verification, and Room staging; it closes/zeros the exact array only after every SQLCipher and Room handle that may retain it has closed. The same array object must reach ATTACH and the later `SupportOpenHelperFactory` used by Room staging. The existing helper-wrapper lifecycle work in PRs #4/#5 is evidence for close-time wiping, not permission to introduce a second key owner or wipe early.
- Preserve the source metadata explicitly where export does not copy it, including `user_version`, `application_id`, and non-default `auto_vacuum`, based on a measured metadata inventory. Exact preservation order and behavior for `page_size`, `encoding`, `auto_vacuum`, `journal_mode`, and Room identity remain acceptance tests; do not assume `sqlcipher_export` preserves these values without evidence.
- Return only a bounded result and a target identity/fingerprint after all handles close. Never return passphrase bytes, SQL values, row data, raw exception messages, or private diagnostic paths.
- On any failure, preserve the partial target and return/throw a stable bounded failure code. The adapter must not delete partial output; the coordinator/recovery policy may later remove only a positively identified engine-owned partial target after fresh inventory.
- No source promotion, rename, checkpoint, live database access, Room/Application wiring, or plaintext cleanup is in scope.

**Verified upstream evidence (Android 15 AOSP ATD, SQLCipher 4.15.0):**

- PR #2 / run [41507246209](https://github.com/operaboys/Atlas-Prototype/actions/runs/41507246209): 8 instrumentation tests passed, including bound 32-byte `byte[]` ATTACH, export, reopen with the same bytes, and rejection of a different key. Artifact 13170979767, SHA-256 `37fa488394319696fa8e2f6817a0d9df786ea4a4da38563f8d67530032ff76fd`.
- PR #3 / run [41510342606](https://github.com/operaboys/Atlas-Prototype/actions/runs/41510342606): 9 instrumentation tests passed, including plaintext Room v1 fixture export to a separate encrypted staging file and Room 1→2 migration. Artifact 13173078042, SHA-256 `92ab5e10f3d041eb7cb28d5c2608139903a8849b3909e164937b85641d3d3285`.
- PR #4 / run [41514609769](https://github.com/operaboys/Atlas-Prototype/actions/runs/41514609769): 10 instrumentation tests passed, including passphrase buffer zeroization after Room close. Artifact 13174737666, SHA-256 `9be3e1ca6849aa02d37f90733e28196d82670d0cfb695c8cce52dc7577476335`.
- PR #5 / run [41540399184](https://github.com/operaboys/Atlas-Prototype/actions/runs/41540399184): 10 instrumentation tests passed, including malformed unwrapped-key buffer clearing and lazy helper-factory failure cleanup. Artifact 13187475132, SHA-256 `13e1362184fbde6c2b886c1993efdebbf65d78fcd9e73dc6f733bcdde22014b3`.
- The four runs validate API behavior and adjacent key/Room lifecycle paths. They do not validate a reusable `SqlCipherExportAdapter`, injected export failure handling, metadata preservation, or the complete migration.

**Implementation acceptance tests:**

1. JVM fake-driver tests prove the exact resource order, target create-new/no-overwrite behavior, bounded failure mapping, DETACH-on-post-ATTACH-failure, unconditional source close, and no fingerprint before successful close.
2. Android instrumentation reuses the proven byte-array ATTACH/export path and verifies output reopen through the existing 32-byte passphrase mode.
3. Failure injection covers source open, ATTACH, export query, cursor close, DETACH, source close, and output fingerprint. Every opened resource is closed/attempted in the defined order; partial output is retained.
4. Verify that the lease remains non-zero through all handles' lifetimes, that the exact same array object is used for ATTACH and Room's `SupportOpenHelperFactory`, and that lease close zeroes it only after all handles close.
5. Verify wrong-key rejection, output file/sidecar inventory after close, and metadata preservation against the working-copy inventory. Until the metadata matrix is measured and passes, the adapter must not claim `OUTPUT_READY`.

**Implementation status (2026-11-05):** `SqlCipherExportAdapter.kt` now defines `EncryptedTempTarget`, `ExportArtifact`, the bounded failure-code model, injectable driver/cursor/filesystem boundaries, and the Android SQLCipher 4.15.0 driver. It validates the working-copy manifest and each file fingerprint before opening SQLite; requires an existing target parent; creates the target exclusively; checks source integrity and captures the six-field metadata inventory; binds the exact lease array to ATTACH; closes the export cursor before DETACH; always attempts source close; then opens the encrypted target with the same array, restores the three non-preserved metadata fields, checks integrity and exact metadata equality, closes the target, rejects residual sidecars, and fingerprints only the closed output. Partial output is intentionally retained on every failure. The adapter never closes the lease and has no promotion or active-database authority.

The Android 15 metadata instrumentation now exercises the adapter itself, verifies the exported row and full metadata inventory, and confirms the lease array remains usable through reopen and is zeroed only after the test closes all handles. `SqlCipherExportAdapterTest` adds ten JVM fake-driver tests for resource order, exact array identity, no-overwrite, changed working-copy rejection, ATTACH failure, cursor-close failure, missing export result, DETACH failure, source-close failure, metadata mismatch, and target-close failure. The existing manual-only Migration Engine Unit Tests workflow now selects this suite. The Android instrumentation workflow remains `workflow_dispatch` only and is unchanged.

**Remaining gates:** the caller must still guarantee the working copy is recovered, inspected, and has no external writers before export; manifest validation cannot prove the absence of an unrelated process holding an open file descriptor. The new JVM suite and Android instrumentation must be manually dispatched and inspected before this implementation is marked PASS. No end-to-end coordinator, Room/Application wiring, promotion, or active database integration is implemented.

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
    fun verify(target: EncryptedArtifact, passphrase: MigrationPassphraseLease): CipherVerificationReport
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
    fun validate(target: EncryptedArtifact, passphrase: MigrationPassphraseLease): RoomStagingReport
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

## 7. Resolved contract decisions before implementation

The contract review resolves the design choices below. These decisions define interfaces and safety behavior; they do not claim that Android filesystem behavior or migration execution has been tested.

1. **Database access barrier:** define a mandatory `SourceQuiescenceGate` lease. The engine refuses snapshot capture unless it holds that lease. The current application has no such barrier; no production adapter or application integration will be added in this stage. Unit/instrumentation tests use an explicit fixture-only gate. Eventual integration requires a separate approval and must prevent new Room opens and wait for every existing Room connection/transaction to close.
2. **Passphrase ownership:** use a `MigrationPassphraseLease` that owns the exact provider-returned 32-byte array. The same array object is passed directly to `SupportOpenHelperFactory` and bound as `byte[]` for ATTACH. The lease remains open until every SQLCipher/Room helper, database, and cursor is closed, then zeroes that array exactly once. The engine must pass the lease's exact `bytes` object to both consumers; copying the array is forbidden. Before acquiring it, the engine must inspect journal, artifact inventory, and key metadata state. If any encrypted migration artifact or prior-key evidence exists while metadata is missing/corrupt, return `BLOCKED`; never call a get-or-create path that could generate a replacement key.
3. **Durable journal write:** do not rely on `AtomicFile` alone as proof of parent-directory durability. Write a same-directory temporary journal, flush its file descriptor, atomically rename it over the journal using `Os.rename`, then open and `Os.fsync` the parent directory. If any step fails, the transition is not durable and the following side effect is forbidden. This primitive remains subject to Android 15 app-private-filesystem fault tests before any live-source promotion is permitted.
4. **Snapshot sidecars:** capture only while the quiescence lease is held. Snapshot the main DB plus each present regular `-wal` or `-journal` file as a stable set; do not copy `-shm`. If both WAL and rollback journal coexist, a sidecar is non-regular, or an unknown sidecar is present, return `BLOCKED` pending an explicit supported-case test. Copy to a new snapshot directory, flush each file, verify the manifest, and re-inventory the source. Open/recover only a separate working copy; never open the immutable recovery snapshot for recovery/checkpoint writes.
5. **Metadata contract:** inventory at minimum `user_version`, `application_id`, `auto_vacuum`, `page_size`, `encoding`, `journal_mode`, and Room schema identity. Preserve the first four file-level values where applicable; `encoding` must match; `journal_mode` is normalized to the engine's documented sealed-target mode rather than blindly copied. Connection-local PRAGMAs are recorded separately and are not treated as persistent database metadata. Any unrecognized non-default persistent setting blocks export until its handling is specified. Actual v1/v2 fixture values must be measured in the dedicated metadata-inventory test before implementation acceptance.
6. **Bounded-memory row verifier:** use canonical row encoding followed by SHA-256 per row and fixed-width 32-byte digest records in app-private no-backup spool files. Sort each table's digest stream with bounded-memory external merge sort, then compare sorted streams including duplicate multiplicity. Initial implementation memory ceiling is 8 MiB for sort buffers; disk capacity preflight reserves both source/target spool sizes plus merge workspace. This is cryptographic multiset equivalence (collision resistance assumption), not a mathematical byte-for-byte proof. Spool contains digests only, never row values, and is removed only after the verification result is durably journaled.
7. **Error taxonomy:** use the bounded codes in architecture §13 as the base. Add only stable machine-readable codes when required; raw exception messages, SQL, paths, row values, and secrets are excluded from journal and diagnostics. Unknown errors map to `INTERNAL_UNCLASSIFIED` with a correlation/run ID.
8. **Cancellation:** use an explicit cancellation token, not a coroutine dependency. Honor cancellation at safe checkpoints before `PROMOTION_INTENT`; persist a resumable state and preserve all artifacts. Once `PROMOTION_INTENT` is durable, defer cancellation until the engine reaches `FINAL_VERIFIED`, `RESTORED_FROM_BACKUP`, or a fail-closed `BLOCKED` state. Process death remains handled by journal recovery.
9. **Recovery call semantics:** `inspectAndRecover()` never starts a new migration. `migrate()` first resolves any prior run; if recovery did work, it returns `RECOVERED` and does not silently start a second migration in the same call. A later explicit call may start from a clean state.
10. **State model authority:** the state enum, durable-transition ordering, and recovery decision table in [Migration Engine State Model](migration-engine-state-model.md) are normative. The architecture's earlier illustrative diagrams are superseded where they differ.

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


## 10. Normative state and recovery contract

The complete enum, transitions, required evidence, observed-artifact rules, and crash matrix are in [Migration Engine State Model](migration-engine-state-model.md). That document is normative for implementation. The earlier architecture state diagram is a conceptual overview only where it conflicts with the normative model. A source-quiescence lease and passphrase lease are explicit API dependencies, not nullable flags.

Minimum API refinements:
- `DatabaseMigrationEngine` receives explicit dependencies and an explicit source layout; it does not discover the active database through `Context`.
- Snapshot capture requires a non-null `SourceQuiescenceLease`; there is no no-op/default implementation. The engine API accepts the acquired lease explicitly (or acquires it through an injected gate); never infer quiescence from the file lock.
- SQLCipher export requires an open `MigrationPassphraseLease`; no raw `ByteArray` is accepted without an owner.
- Every operation accepts a `MigrationCancellationToken`; cancellation is deferred after durable `PROMOTION_INTENT`.
- Recovery policy remains pure: it returns a typed action and exact evidence requirements; it performs no I/O and cannot mutate journal/files.
- `CLEANED` is persisted before the journal is cleared. If clearing fails, repeated recovery confirms no engine-owned plaintext artifacts remain and retries only journal clearing.

## 11. Explicit non-goals

- No active database open, close, rename, copy, or mutation.
- No change to `AtlasPrototypeApplication`, its lazy plaintext Room builder, startup recovery, repositories, schema, bootstrap, or migration wiring.
- No SQLCipher factory integration into the active app database.
- No passphrase format conversion or Raw Key mode.
- No plaintext cleanup or user-data deletion.
- No workflow trigger changes, PR creation, merge, or rebase.
- No claim that any contract is implemented or tested by this document.


### SourceQuiescenceGate implementation status (2026-11-04)

Implemented as a standalone, Android/Room-independent fair shared/exclusive admission barrier in `SourceQuiescenceGate.kt`.

- Normal database operations must hold `SourceDatabaseAccessLease` for the entire operation/transaction lifetime.
- Migration obtains `SourceQuiescenceLease`; once an exclusive waiter is queued, later readers are blocked, existing readers drain, and only then is exclusive ownership granted.
- Both acquisition paths use a bounded timeout budget. Thread interruption maps to `INTERRUPTED` and the interrupt flag is restored. Timeout maps to `TIMEOUT`; nested acquisition on the same thread is rejected as `REENTRANT_ACQUISITION`.
- Leases are idempotent and may be closed by a different thread.
- This is a coordination primitive only. It does not close Room, inspect SQLite handles, checkpoint WAL, copy files, or prove that callers have correctly wrapped every database access.
- The class is not wired into `AtlasPrototypeApplication`, `AtlasExecutionDatabase`, repositories, Room builders, startup recovery, or the active database. Integration remains a separate safety-gated change.
- JVM test class: `SourceQuiescenceGateTest`. Run #9 validated eight methods in this class as part of 50 total JVM tests. A ninth method now covers interrupting a writer while it is blocked behind an active reader, checking `INTERRUPTED`, restored interrupt status, queue cleanup, and renewed reader admission. This new test is committed but not yet CI-validated.


### Metadata characterization CI failure and fixture correction (2026-11-04)

- First manual instrumentation run: [run 41898994922](https://github.com/operaboys/Atlas-Prototype/actions/runs/41898994922), branch `migration-engine/sqlcipher-export-adapter`, tested commit `9fabe31a7fc2d4183fad98e1cabe240a5360110a`.
- Build and Android 15 AOSP ATD emulator startup succeeded. Instrumentation executed 11 tests: 10 passed, 1 failed.
- JUnit and logcat pinpointed the failure to `createPlaintextFixture()`, line 106: Android SQLite `execSQL("PRAGMA journal_mode = DELETE")` rejects result-producing PRAGMAs because they must be executed through a query API. The failure occurred before SQLCipher ATTACH/export; therefore this run provides no metadata-preservation measurement.
- Corrected the fixture to run the journal-mode PRAGMA with `rawQuery()`, assert a result row, and assert the selected mode is `delete`.
- Correction commit: `6222156247c69a1000ae7ec82ec5fcd7e99e17c9`.
- Scope: instrumentation fixture only. No production adapter, active Room/database path, bootstrap, schema, migration behavior, workflow triggers, PR creation, or merge changed.
- Status: fixture correction committed; manual CI rerun pending. Metadata contract remains UNKNOWN until a successful run records source and exported target values.


### Android 15 instrumentation rerun blocked by runner KVM availability (2026-11-04)

- Manual run: [run 41900727800](https://github.com/operaboys/Atlas-Prototype/actions/runs/41900727800), branch `migration-engine/sqlcipher-export-adapter`, checked out commit `4e615ddad92a2afd6bc5045a2f2f5511c154ff29`.
- `assembleDebug assembleDebugAndroidTest` completed successfully (BUILD SUCCESSFUL). Disk cleanup also passed and reported 29,146 MB available.
- Job failed in the existing `Enable KVM group permissions` step before emulator launch. The shell exited 1 at `test -r /dev/kvm -a -w /dev/kvm`; the emulator step was skipped and no instrumentation report artifact was produced.
- This is a hosted-runner capability/availability failure, not a test assertion or source compilation failure. It provides no new evidence about the corrected PRAGMA fixture or SQLCipher metadata preservation.
- The same KVM setup and Android 15 AOSP ATD emulator profile have succeeded in prior Atlas CI run [41353468207](https://github.com/operaboys/Atlas-Prototype/actions/runs/41353468207). Therefore the narrow next action is a manual rerun on a fresh hosted runner; do not change emulator profile or source code based on this infrastructure-only failure.
- Status: fixture correction is compiled but instrumentation remains NOT RUN after correction; metadata preservation remains UNKNOWN. No workflow trigger change, active database change, PR creation, or merge.

### SQLCipher export metadata characterization — run #3 correction and fixture update (2026-11-04)

- Manual run [41901749636](https://github.com/operaboys/Atlas-Prototype/actions/runs/41901749636) tested branch `migration-engine/sqlcipher-export-adapter` at commit `631864368a75af66ef092579754ede5a65cb067f`. KVM permission setup and Android 15 AOSP ATD emulator startup passed; 11 instrumentation tests ran, 10 passed and 1 failed.
- Artifact [instrumentation reports](https://github.com/operaboys/Atlas-Prototype/actions/runs/41901749636/artifacts/13358038256), ID `13358038256`, SHA-256 `239526ceb53ea4bcfcadcdf2a57aff1cb19506f47e88ecea87a94e447568d965`, was downloaded and inspected. The exact failure was the fixture assertion after `rawQuery("PRAGMA journal_mode = DELETE", null)`: Android returned `DELETE journal mode must be selected`, not `delete`.
- The failure occurred in `createPlaintextFixture()`, before source metadata inventory, ATTACH, or `sqlcipher_export`. Therefore metadata preservation remains UNKNOWN / NOT MEASURED. Run #3 supersedes the prior run #2 KVM-blocked interpretation; no KVM workflow change is warranted.
- Approved fixture-only correction committed as [`182fc2e3774f901fe6657907182282ffb8e03a9f`](https://github.com/operaboys/Atlas-Prototype/commit/182fc2e3774f901fe6657907182282ffb8e03a9f): open the disposable source fixture using `SQLiteDatabase.OpenParams.Builder`, set open flags to READWRITE + CREATE_IF_NECESSARY, request `JOURNAL_MODE_DELETE`, then read back and assert the actual journal mode. The app uses compileSdk 35; Android documents `setJournalMode` as available from API 28, so the API 35 emulator satisfies the requirement.
- Scope is limited to this instrumentation fixture and files under the app cache. No production adapter, active database, Room/Application/bootstrap/schema/migration wiring, passphrase/key format, workflow file/trigger, PR, or merge was changed.
- Current status after this commit: fixture correction is committed but NOT YET CI-VALIDATED. Metadata contract remains UNKNOWN until a successful run inspects all source and target metadata values.
- Next action: manually dispatch the existing [manual-only instrumentation workflow](https://github.com/operaboys/Atlas-Prototype/actions/workflows/migration-engine-sqlcipher-export-instrumented.yml) on `migration-engine/sqlcipher-export-adapter`, then inspect the JUnit report and actual metadata inventory. Do not proceed to adapter implementation until this gate passes.

### SQLCipher export instrumentation run #4 — KVM unavailable before emulator (2026-11-04)

- Manual run [41904617484](https://github.com/operaboys/Atlas-Prototype/actions/runs/41904617484), branch `migration-engine/sqlcipher-export-adapter`, checked out commit `7a5d41db13eb692870f45b51037c51630c834133`.
- `assembleDebug assembleDebugAndroidTest` succeeded; disk cleanup reported 29,146 MB available. The job then failed in the existing `Enable KVM group permissions` step at `test -r /dev/kvm -a -w /dev/kvm`. The Android emulator step was skipped and no instrumentation artifact was produced.
- This run did NOT execute the newly corrected `OpenParams` fixture. It gives no evidence for or against the fixture correction and no metadata-preservation measurement. The previous run #3 (41901749636) did reach the Android 15 emulator and execute 11 tests, but failed at the earlier journal-mode fixture assertion.
- Root classification for run #4: hosted-runner KVM device unavailable or not readable/writable after the udev rule. This is an infrastructure gate, not a Kotlin compile failure or SQLCipher assertion.
- Current state: source fixture correction commit `182fc2e3774f901fe6657907182282ffb8e03a9f` is present at branch head (with docs commits after it), but remains NOT CI-VALIDATED. Metadata preservation remains UNKNOWN / NOT MEASURED.
- No workflow change, trigger change, production adapter, active database/Room/bootstrap/schema/migration change, key-format change, PR, or merge was made. The manual-only trigger is intact.
- Recommended next design: make the manual workflow resilient to runners without `/dev/kvm` by detecting KVM availability and selecting an explicit software-emulation fallback, while retaining hardware acceleration when available. This requires workflow-only execution behavior changes and should be reviewed/approved before implementation; software emulation may be materially slower and may require timeout tuning. Do not modify test source again until the corrected fixture actually runs.


### Manual SQLCipher export workflow: KVM auto-detection fallback (2026-11-04)

- User approved a workflow-only reliability correction after run [41904617484](https://github.com/operaboys/Atlas-Prototype/actions/runs/41904617484) failed before emulator launch because the hosted runner did not expose a readable/writable `/dev/kvm` device.
- Workflow commit: [`08c3310dcef653ded3391a9a4a92c21ecc07cf79`](https://github.com/operaboys/Atlas-Prototype/commit/08c3310dcef653ded3391a9a4a92c21ecc07cf79).
- In `.github/workflows/migration-engine-sqlcipher-export-instrumented.yml`, removed only the final hard-failing `test -r /dev/kvm -a -w /dev/kvm` from the KVM permissions step and changed `disable-linux-hw-accel: false` to `disable-linux-hw-accel: auto`.
- Verified against the upstream `reactivecircus/android-emulator-runner@v2` action source: `auto` checks read/write access to `/dev/kvm`; it enables hardware acceleration when KVM is available and disables hardware acceleration when it is not. The existing udev permission setup remains in place.
- Kept the workflow manual-only (`workflow_dispatch`). No push, pull-request, schedule, or other automatic trigger was added.
- All emulator and test configuration remains unchanged: Ubuntu 24.04, Android API 35, `aosp_atd`, x86_64, 2 cores, 2048M RAM, 512M heap, 300-second boot timeout, 35-minute job timeout, existing emulator options, Gradle commands, and report artifact upload.
- Risk retained and explicit: software emulation can be substantially slower on a runner without KVM. The 35-minute timeout was deliberately not changed in this approved narrow edit; if the fallback reaches emulator startup but times out, assess that run's logs before proposing a separate timeout change.
- Validation status: workflow file update committed and requires a fresh manual CI dispatch. No CI result for commit `08c3310...` is claimed yet. The OpenParams metadata fixture remains NOT CI-VALIDATED; metadata preservation remains UNKNOWN / NOT MEASURED until the instrumentation test runs through ATTACH/export and its JUnit/source-target metadata values are inspected.
- Scope: workflow configuration only. No Kotlin fixture or production adapter changes, active database/user data, Room/Application/bootstrap/schema/migration wiring, SQLCipher passphrase mode, branch topology, PR state, or merge was changed. PRs #1–#5 remain open and unmerged.
- Next gate: manually dispatch [Migration Engine SQLCipher Export Instrumentation](https://github.com/operaboys/Atlas-Prototype/actions/workflows/migration-engine-sqlcipher-export-instrumented.yml) on `migration-engine/sqlcipher-export-adapter`, then inspect the complete job log and uploaded JUnit artifact.



### SQLCipher export metadata restoration component (2026-11-05)

- Run [41906081418](https://github.com/operaboys/Atlas-Prototype/actions/runs/41906081418) reached Android 15 instrumentation and executed 11 tests: 10 passed, 1 failed in `exportPreservesDatabaseMetadataInventory`.
- The observed raw `sqlcipher_export` output preserved `page_size=4096`, `encoding=UTF-8`, and `journal_mode=delete`, but reset `auto_vacuum` from 1 to 0, `user_version` from 17 to 0, and `application_id` from 1096043603 to 0. This confirms the raw export call alone does not satisfy the metadata-preservation contract.
- Added standalone `SqlCipherExportMetadataRestorer`: after export is detached and the encrypted target is opened with the existing 32-byte passphrase, it applies the source `auto_vacuum` mode, runs `VACUUM` so the mode takes effect on the populated target, restores `application_id` and `user_version`, then reads all three values back and fails closed if any differ.
- Updated the instrumentation test to invoke this component against the disposable encrypted target before comparing the full source/target metadata inventory.
- Changes are limited to the isolated migration component and cache-backed instrumentation fixture. No active DB, Room/Application wiring, bootstrap, schema, user data, migration integration, passphrase format, workflow trigger, PR, or merge was changed.
- Validation status: implementation and test changes are committed; Android instrumentation validation is PENDING. The existing workflow remains manual-only. Do not mark metadata preservation PASS until a fresh run on this commit passes and its JUnit artifact is inspected.


### SQLCipher export metadata restoration — instrumentation PASS (2026-11-05)

- Manual workflow run [41908667007](https://github.com/operaboys/Atlas-Prototype/actions/runs/41908667007) completed successfully on branch `migration-engine/sqlcipher-export-adapter`, commit `71c36e4b3c2459ee451c309187b77d66836fa289`.
- Android 15 AOSP ATD emulator booted; `connectedDebugAndroidTest` completed all 11 tests. JUnit artifact [13362396295](https://github.com/operaboys/Atlas-Prototype/actions/runs/41908667007/artifacts/13362396295) reports `tests=11`, `failures=0`, `errors=0`, `skipped=0`.
- Specifically, `SqlCipherExportMetadataContractInstrumentedTest.exportPreservesDatabaseMetadataInventory` passed after invoking `SqlCipherExportMetadataRestorer`; the complete source/target metadata inventory equality assertion passed, covering page size, encoding, auto_vacuum, journal mode, user_version, and application_id.
- The other passing coverage includes SQLCipher 32-byte ByteArray ATTACH/export/reopen, encrypted DB persistence and incorrect-passphrase rejection, Keystore protector persistence/tamper/missing-metadata failure paths, Room staging V1→V2 fixture migration, passphrase buffer lifecycle, concurrent provider instances, and G2 callback off-main-thread processing.
- Build and instrumentation logs both report success. No failure, error, or skipped tests in JUnit.
- This validates the standalone restorer and disposable instrumentation fixture only. It does NOT authorize or demonstrate integration into Atlas's active database, Room/Application wiring, bootstrap, schema, user data, or migration execution path.
- Workflow remains manual-only (`workflow_dispatch`). No workflow trigger or emulator configuration changed for this run. No PR was merged.
