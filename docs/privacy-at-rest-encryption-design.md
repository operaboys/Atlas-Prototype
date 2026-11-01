# Privacy At-Rest Encryption Design

Status: Proposed design; implementation not yet enabled.

Branch: `g2/privacy-hardening`

## 1. Current exposure

The Room database `atlas-executions.db` is currently opened with the platform SQLite implementation. The `directory_executions` projection stores operational values including the directory name, parent reference, created-location reference, user-facing error text, and technical error details as ordinary SQLite text columns. The journal is intentionally categorical and contains no free-form payloads, but it is in the same unencrypted database file.

The manifest disables Android application backup. This is useful but is not a substitute for database encryption.

## 2. Decision

Use full-database encryption with SQLCipher for Android, integrated through Room's `SupportOpenHelperFactory` (Room 2 integration). Do not implement ad-hoc encryption independently for each Room column.

Reasons:
- Protects all Room tables and indexes consistently, including future tables that might otherwise be missed by a field allow-list.
- Keeps the existing Room DAO/repository and transaction model.
- Uses the maintained `sqlcipher-android` project, not the deprecated `android-database-sqlcipher` artifact.
- Supports Android API 26+ and arm64, which covers the prototype's current minSdk and target device architecture.

The exact compatible SQLCipher and androidx.sqlite versions must be pinned and verified in CI before integration.

## 3. Key hierarchy

1. Generate a cryptographically random 256-bit database passphrase on first launch.
2. Generate an AES-256-GCM wrapping key in Android Keystore. Do not require biometric/device credential authentication for the initial prototype because background startup recovery must be able to open the database without an interactive prompt. Revisit this threat-model decision before production.
3. Wrap the random database passphrase with the Keystore key using AES/GCM/NoPadding and a fresh IV.
4. Persist only the wrapped passphrase and IV in app-private, no-backup storage. Never persist the plaintext passphrase, hard-code it, log it, or put it in source control.
5. Load SQLCipher before opening Room; unwrap the passphrase in memory and pass it to SQLCipher. Clear mutable byte arrays on a best-effort basis after the open helper has consumed them.

If the Keystore key is invalidated, missing, or cannot decrypt the wrapped passphrase, fail closed. Do not silently create a new database or overwrite the old one. Surface a recoverable, privacy-safe storage error and preserve the encrypted database for diagnosis/recovery.

Hardware-backed Keystore support is device-dependent; do not claim StrongBox or hardware backing unless queried and verified on the device.

## 4. Existing plaintext database migration

SQLCipher cannot encrypt an existing plaintext database in place. Use the documented SQLCipher export flow to create a separate encrypted copy.

Migration requirements:
- Run before any Room instance opens the legacy database and before startup recovery accesses the repository.
- Use distinct source and destination filenames; never export over the source file.
- Ensure the app has exclusive access and no open Room/SQLite handles.
- Export the complete database, including Room metadata, schema version, tables, indexes, and data.
- Open the encrypted destination with the derived key and validate its SQLCipher key, Room schema version, expected tables, row counts, and representative repository reads.
- Only after successful validation, atomically promote the encrypted database to the canonical filename and retain a recoverable backup until the promotion is confirmed.
- Persist an explicit migration state so process death at every step is idempotently recoverable.
- If any stage fails, leave the original plaintext database untouched and do not start the application against a partially migrated database.

Do not promise secure physical erasure of the old plaintext file on flash storage. After successful promotion, remove the old logical file and its SQLite sidecars as best effort; document that flash wear-levelling and storage snapshots prevent a guarantee that every historical physical page is overwritten.

## 5. Crash consistency and startup ordering

The database/key bootstrap must complete before:
- constructing the Room database,
- constructing the execution repository,
- running `ExecutionStartupRecovery`,
- accepting new directory-creation requests.

A bootstrap failure must block writes and dispatch. It must never fall back to plaintext SQLite or generate a replacement key automatically.

The migration state machine should distinguish at least:
- no legacy database / first encrypted creation,
- legacy database detected,
- encrypted export in progress,
- encrypted export validated,
- encrypted database promoted,
- migration complete,
- recoverable migration failure.

## 6. Backups and other copies

- Keep `android:allowBackup="false"` and review Android 12+ data-extraction rules if they are added later.
- Review database `-wal`, `-shm`, journal, temporary export, and crash-recovery files. Confirm SQLCipher configuration protects database journals and that no plaintext export or temporary copy remains after a successful migration.
- Do not export database files through diagnostics or clipboard features.
- Any future diagnostic export must be a separate explicit, redacted, allow-listed format.

## 7. Verification plan

Unit/instrumentation and CI coverage must include:
- Keystore key creation, wrap/unwrap round-trip, fresh IV handling, and authentication failure.
- Missing/corrupt wrapped-key metadata fails closed without replacing the database.
- New install creates an encrypted database from the outset.
- Existing v1 and v2 plaintext Room databases migrate without losing execution projections or journal rows.
- Export interruption at each state resumes safely or preserves the source.
- Wrong key cannot open the encrypted database.
- Database file does not expose the SQLite header or plaintext sentinel values.
- Room migrations (including 1→2) still run against the encrypted database.
- Startup recovery runs only after encryption bootstrap succeeds.
- APK contains required SQLCipher native libraries for supported ABIs.

CI success is not device acceptance. At least one real Android-device test is required for Keystore behavior, native SQLCipher loading, process-death migration recovery, and storage compatibility.

## 8. Explicit non-goals

- No automatic deletion/retention policy is enabled by this design.
- No biometric prompt is introduced in this stage.
- No cloud key escrow or remote telemetry.
- No claim of protection against a fully compromised/rooted device while the app is running and the database key is in process memory.
- No claim that logical deletion securely overwrites flash storage.

## 9. Implementation sequence

1. Pin and validate SQLCipher / Room 2 dependency compatibility and ABI packaging in CI.
2. Implement and test the Keystore-backed key provider independently.
3. Implement the one-time plaintext-to-encrypted migration state machine and crash recovery.
4. Integrate the encrypted SupportOpenHelperFactory into the single Room construction path.
5. Add tests for schema migration, journal preservation, wrong-key behavior, and no plaintext fallback.
6. Run CI and inspect the APK/native libraries.
7. Perform device acceptance before considering the privacy-hardening branch complete.


## 10. 2026-11-02 clarification — SQLCipher Raw Key representation

This addendum supersedes the generic “32-byte passphrase” wording in §3 and §7 for the pinned SQLCipher Android 4.15.0 integration. The provider's 32 cryptographically random bytes are externally generated raw key material, not a user-entered passphrase. Zetetic's documented Raw Key representation is the ASCII/UTF-8 BLOB literal `x'<64 hex digits>'`, which directs SQLCipher to use the exact 32-byte key without passphrase KDF. The literal must be created only at the SQLCipher boundary, never logged or persisted, and must be tested through the pinned 4.15.0 APIs for Room open/reopen and ATTACH KEY binding.

Source inspection of 4.15.0 also confirms `SupportOpenHelperFactory` retains the caller's `byte[]` reference and neither it nor `SupportHelper.close()` clears that array. The owning migration/staging lifecycle must close all helpers and explicitly wipe its owned buffers. The existing encrypted factory's successful-return path does not yet meet that lifecycle requirement.

Status remains **PROPOSED**. This clarification does not authorize production integration or migration execution. See [ADR-001](adr/ADR-001-sqlcipher-room-migration.md) and the [migration-engine spike findings](migration-engine-architecture-recovery-protocol.md#19-technical-spike-findings--2026-11-02).


## 11. Superseding SQLCipher Android 4.15.0 key API clarification — 2026-11-02

The earlier Raw Key wording in this document is not the selected Room integration path. Inspection of the pinned Android 4.15.0 source shows that `SQLiteConnection` passes the configured password `byte[]` to native `nativeKey(connectionPtr, password)`. The existing `SupportOpenHelperFactory` and encrypted Room factory use this byte-array passphrase API. To preserve compatibility with any encrypted database already created by the current factory, the migration design retains the exact existing 32-byte byte-array passphrase semantics; it does not convert the bytes to the SQLCipher Raw Key literal. The migration ATTACH operation must bind that same byte array and prove successful export/reopen with the pinned version before implementation.

The Raw Key approach is a distinct keying mode and would bypass passphrase KDF; it is not a transparent encoding conversion and is not selected for the current Room factory. See [ADR-001](adr/ADR-001-sqlcipher-room-migration.md) and the [migration-engine key-format decision](migration-engine-architecture-recovery-protocol.md#21-key-format-decision-resolution--2026-11-02).
