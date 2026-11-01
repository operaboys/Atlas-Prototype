# ADR-001: SQLCipher-backed Room persistence and recoverable SQLite migration

- **Status:** ACCEPTED — user architecture approval received on 2026-11-02
- **Date:** 2026-11-02
- **Scope:** Atlas-Prototype persistence at rest; standalone migration engine only
- **Canonical trigger:** Project-Atlas, `canonical/10_Technical_Implementation.md`, §57 (new persistence technology / security-sensitive behavior)
- **Related design:** [Migration Engine Architecture & Recovery Protocol](../migration-engine-architecture-recovery-protocol.md)
- **Related prior design:** [Privacy At-Rest Encryption Design](../privacy-at-rest-encryption-design.md)

## Context

The active Room database `atlas-executions.db` is currently plaintext SQLite. Room schema version is 2 and the supported historical path includes the existing 1→2 migration. SQLCipher Android 4.15.0 and AndroidX SQLite 2.6.2 are already pinned in the prototype; Room remains 2.6.1. The encrypted Room factory and Keystore-wrapped key provider exist, but the factory is not wired into `AtlasPrototypeApplication`.

The existing provider generates 32 cryptographically random bytes and wraps them with Android Keystore AES-256-GCM. Only ciphertext and IV are persisted. The 8-independent-provider concurrency test and existing encrypted-database reopen/wrong-key tests are present. Those tests currently prove same-byte key reopen behavior, but they do not prove SQLCipher's documented Raw Key representation or the complete plaintext-to-encrypted migration.

Migration is data-critical. The plaintext source must remain authoritative until a separate encrypted copy has passed data equivalence, SQLCipher integrity, Room staging, backup, and recovery checks. A process interruption must be recoverable from durable journal state and actual file fingerprints.

## Decision proposed

1. **Keep full-database SQLCipher encryption through Room 2's `SupportOpenHelperFactory`.** Do not introduce per-column encryption. Keep the currently pinned dependency set unchanged during this decision.
2. **Retain the existing 32-byte `byte[]` passphrase mode for Room and migration.** Exact SQLCipher Android 4.15.0 source inspection shows `SQLiteConnection` passes the configured byte array to native `nativeKey(connectionPtr, password)`, and the factory stores that same byte-array reference. This is the established behavior used by the current encrypted factory and its reopen tests. Do not convert the bytes to a Raw Key literal: that would bypass passphrase KDF and change the effective encryption key. Use the same byte-array passphrase semantics for the encrypted Room factory and for the ATTACH KEY binding. The bound-blob behavior must be proven by instrumentation before implementation. The Raw Key literal is rejected for this Room integration unless a separately reviewed custom open-helper path is designed and proven.
3. **Use bound SQL parameters for ATTACH values.** The pinned 4.15.0 `SQLiteDatabase.execSQL(String, Object[])` API supports `String` and `byte[]` bind values. The proposed statement is `ATTACH DATABASE ? AS encrypted KEY ?`, with the staging path and Raw Key literal supplied as bound values. The exact SQLCipher parser behavior for a bound Raw Key literal must pass an Android instrumentation test before the adapter is considered verified. Do not interpolate paths or key material into SQL.
4. **Use the SQLCipher export sequence on a disposable working copy:** attach the encrypted staging database, execute `SELECT sqlcipher_export('encrypted')` through a result-capable query API and close its cursor, then `DETACH DATABASE encrypted`. Close all handles before fingerprinting or promoting the output. Do not call `execSQL` for the export SELECT unless a test proves the API's behavior; the 4.15.0 source documents `execSQL` as a non-result statement API.
5. **Make key-buffer ownership explicit.** In SQLCipher Android 4.15.0, `SupportOpenHelperFactory` stores the supplied `byte[]` reference directly; `SupportHelper` passes that same reference to `SQLiteOpenHelper`, which stores it in `mPassword`. Neither factory nor helper clears the array on `close()`. The migration/staging owner must retain the mutable key buffer only for the required open-helper lifetime, close every database/helper, then explicitly zero every owned copy in a `finally` path. Do not claim the library clears it. The current encrypted factory's successful-return path does not currently zero its buffer; that remains a separate follow-up correction and must not be silently treated as solved by this ADR.
6. **Validate Room staging using a unique simple filename in the app database directory.** Build the staging Room database with that filename, the pinned SQLCipher factory, and the existing explicit Room migrations. This avoids depending on undocumented absolute-path behavior in Room's name parameter and keeps the staging file on the same directory/filesystem as the live DB. Verify the exact Room 2.6.1 behavior and v1→v2 migration with instrumentation.
7. **Use a same-directory POSIX rename primitive for promotion.** Android's `Files.move(..., ATOMIC_MOVE)` documentation says replacement of an existing target is implementation-specific when ATOMIC_MOVE is selected. Do not rely on that API to replace the existing live database. The candidate is `android.system.Os.rename(tempPath, livePath)`, which maps to the platform rename operation and atomically replaces an existing regular-file target on supported Linux filesystems. After the rename, fsync the parent directory through an opened directory file descriptor. This is a platform contract candidate, not yet a device-proven guarantee: preflight and Android 15 device tests must prove same-directory replacement and directory fsync on the app's actual private-storage filesystem. Any unsupported/failed precondition blocks promotion; no copy-overwrite fallback is allowed.
8. **Keep the migration engine isolated.** No change to `AtlasPrototypeApplication`, the active Room database name, startup recovery ordering, or production database path is allowed until the standalone migration engine meets its full Definition of Done and a separate integration change is reviewed.

## Consequences

- Existing 32-byte key material remains the source of entropy and remains protected by the existing AES-GCM/Keystore wrapping hierarchy. Its SQLCipher representation becomes explicit and testable.
- SQLCipher Raw Key encoding is a representation of the existing key, not a new random key. The migration must use the same persisted key; it must never rotate it implicitly.
- The encrypted Room factory must be treated as retaining sensitive key bytes. Explicit ownership, wiping, and lifecycle tests are required.
- The promotion operation is a recoverable multi-file transaction because SQLite sidecars are separate filesystem objects. The durable journal and recovery snapshot remain mandatory.
- Atomic visibility and crash durability are distinct: rename atomicity alone is insufficient; directory fsync and process/device interruption tests are required.
- This ADR does not authorize production integration, plaintext-source deletion, or migration execution on user data.

## Required verification before implementation

- [ ] Instrumented test: prove the existing direct-byte-array passphrase mode creates, reopens, and rejects a wrong key under the pinned 4.15.0 Room factory.
- [ ] Instrumented test: bound `ATTACH DATABASE ? AS encrypted KEY ?` accepts the same 32-byte passphrase as a `byte[]` bind value; `sqlcipher_export` succeeds; DETACH closes the attached database; exported output reopens through `SupportOpenHelperFactory` with the same byte-array passphrase.
- [ ] Verify the exact 4.15.0 passphrase reference lifecycle and prove owned buffers are zeroed only after all helpers are closed.
- [ ] Room 2.6.1 staging test with a unique simple database filename; run the existing v1→v2 migration and semantic repository checks; verify all handles and sidecars are closed/settled.
- [ ] Android API 26+ filesystem test: `Os.rename` atomically replaces an existing file in the same directory; directory `Os.fsync` succeeds; inject process interruption around the rename and directory sync.
- [ ] WAL/rollback-journal snapshot test with the actual source journal mode and all app database handles quiesced.
- [ ] Actual database metadata inventory: `user_version`, `application_id`, `auto_vacuum`, encoding, page size, schema objects, and any non-default collations/extensions.
- [ ] Bounded-memory row multiset verifier test, including duplicate rows and large BLOBs. If cursor APIs materialize an entire BLOB, use chunked SQL reads (e.g. `substr`) or explicitly bound memory by the largest individual value; do not claim constant memory without proof.
- [ ] Full crash/recovery matrix and device acceptance defined in the migration design document.

## Alternatives considered

- **Pass the 32 random bytes directly as a normal passphrase:** rejected as the default representation. Zetetic recommends valid UTF-8 passphrases and documents Raw Key syntax for externally generated random binary key material. A 32-byte arbitrary random array is not guaranteed to be valid UTF-8.
- **Base64-encode the random bytes and use them as a passphrase:** technically provides a valid UTF-8 passphrase with the same underlying entropy, but incurs passphrase KDF work and obscures the fact that the key is externally generated random material. Raw Key syntax is preferred.
- **Use `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)` for promotion:** rejected as the default because Android's API contract says replacement behavior with ATOMIC_MOVE is implementation-specific when the target already exists.
- **Copy bytes over the live database:** rejected because it is not atomic and creates an unsafe partial-file window.
- **Switch the application to encrypted Room before migration/recovery tests pass:** rejected because it could strand or overwrite the only plaintext source.

## References

- SQLCipher Android 4.15.0 source: `SupportOpenHelperFactory`, `SupportHelper`, `SQLiteDatabase.execSQL(String, Object[])`, and `SQLiteOpenHelper`.
- Zetetic, [Technical Guidance: Using Random Values as SQLCipher Keys](https://www.zetetic.net/blog/2019/06/07/technical-guidance-using-random-values-as-sqlcipher-keys/).
- Zetetic, [SQLCipher API](https://www.zetetic.net/sqlcipher/sqlcipher-api/).
- Android, [Files.move](https://developer.android.com/reference/java/nio/file/Files#move(java.nio.file.Path,java.nio.file.Path,java.nio.file.CopyOption...)) and [android.system.Os](https://developer.android.com/reference/android/system/Os).
- Linux man-pages, [rename(2)](https://man7.org/linux/man-pages/man2/rename.2.html) and [fsync(2)](https://man7.org/linux/man-pages/man2/fsync.2.html).


## Acceptance record — 2026-11-02

The user explicitly approved this ADR and delegated the remaining technical sequencing to the assistant: “از نظر من اوکی هستش ولی باز هر چی که خودت صلاح میدونی”. This is recorded as architecture acceptance for the proposed decision and its stated scope. Acceptance does **not** waive the verification checklist, authorize application integration, authorize destructive migration, or permit changes to the active database path. All required technical spikes and the standalone engine Definition of Done remain mandatory.


## Compatibility correction — 2026-11-02

A follow-up inspection of the actual prototype factory found that it currently passes the provider's 32-byte array directly to `SupportOpenHelperFactory`. The prior proposed Raw Key adapter would change the SQLCipher key derivation mode and is not a representation-preserving change for databases already created by that factory. The earlier wording that treated Raw Key encoding as a harmless representation conversion is withdrawn. The architecture remains accepted, but the exact key-format decision is now explicitly gated on compatibility tests and encrypted-artifact inventory. No code path may silently switch existing encrypted databases between passphrase and Raw Key modes.


## Key-format decision resolution — 2026-11-02

Inspection of the pinned 4.15.0 `SQLiteConnection.java` confirms that the configured password byte array is passed to native `nativeKey(connectionPtr, password)`. This is the library's passphrase-mode API. The current Room factory and its tests already use this mode. Therefore the architecture decision is to preserve the existing byte-array passphrase semantics end-to-end, including the ATTACH KEY bind value, rather than convert to SQLCipher Raw Key syntax. This avoids a silent key-format transition and preserves compatibility with any encrypted database created by the current factory. Runtime proof that ATTACH accepts a bound `byte[]` with these semantics remains mandatory.
