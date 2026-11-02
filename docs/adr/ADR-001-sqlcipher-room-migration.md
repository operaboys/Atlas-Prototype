# ADR-001: SQLCipher-backed Room persistence and recoverable SQLite migration

- **Status:** ACCEPTED — architecture decision approved 2026-11-02
- **Decision revision:** 2026-11-03 — passphrase-mode contract reaffirmed and verified
- **Scope:** Standalone migration engine and isolated SQLCipher/Room staging only
- **Canonical trigger:** Project-Atlas, `canonical/10_Technical_Implementation.md`, §57
- **Related design:** [Migration Engine Architecture & Recovery Protocol](../migration-engine-architecture-recovery-protocol.md)

## Context

The active Room database `atlas-executions.db` remains plaintext SQLite. Room schema version is 2 and the supported historical path includes the existing 1→2 migration. SQLCipher Android 4.15.0, AndroidX SQLite 2.6.2, and Room 2.6.1 are pinned in the prototype. The encrypted Room factory and Keystore-wrapped passphrase provider exist, but the factory is not wired into `AtlasPrototypeApplication`.

The provider supplies a 32-byte array. The established and mandatory SQLCipher integration mode is to pass that array directly to `SupportOpenHelperFactory`. This is passphrase mode. No alternate key representation or conversion is part of this ADR.

Migration is data-critical. The plaintext source remains authoritative until a separate encrypted copy has passed data equivalence, SQLCipher integrity, Room staging, backup, and recovery checks. A process interruption must be recoverable from a durable journal and observed file state.

## Decision

1. **Use full-database SQLCipher encryption through Room 2's `SupportOpenHelperFactory`.** Do not introduce per-column encryption. Keep the pinned dependency set unchanged unless a separately reviewed decision authorizes a change.
2. **Preserve the existing 32-byte passphrase mode end-to-end.** Pass the provider's 32-byte array directly to `SupportOpenHelperFactory`. For migration ATTACH, bind the same passphrase as a `byte[]` value. Reopen the exported encrypted database with the same bytes. Do not convert, encode, reinterpret, or derive a second key.
3. **Use bound SQL parameters for ATTACH values.** The pinned 4.15.0 `SQLiteDatabase.execSQL(String, Object[])` API supports `String` and `byte[]` bind values. Use `ATTACH DATABASE ? AS encrypted KEY ?`; bind the staging path and the existing 32-byte passphrase. Never interpolate the path or key into SQL.
4. **Use the SQLCipher export sequence on a disposable working copy.** Attach the encrypted staging database, execute `SELECT sqlcipher_export('encrypted')` through a result-capable query API, close its cursor, then DETACH. Close all handles before fingerprinting or promotion.
5. **Make key-buffer ownership explicit.** SQLCipher Android 4.15.0's `SupportOpenHelperFactory` retains the supplied array reference; its helper path does not clear the array on close. The migration/staging owner must close all database/helper handles before clearing every owned mutable buffer in a `finally` path. Do not clear before lazy helper creation has consumed the key.
6. **Validate Room staging on a disposable encrypted file.** Use a unique simple filename in the app database directory, the pinned SQLCipher factory, and explicit Room migrations. Do not use the active database filename for a staging test.
7. **Use a same-directory atomic replacement candidate only after device proof.** `android.system.Os.rename` followed by parent-directory `Os.fsync` remains a candidate, not an accepted production guarantee. Android 15 tests must prove replacement and directory durability on the actual app-private filesystem. Any unsupported or failed precondition blocks promotion; no copy-overwrite fallback is allowed.
8. **Keep the migration engine isolated.** Do not change `AtlasPrototypeApplication`, the active Room database name/path, startup recovery ordering, schema, bootstrap, or repositories in this stage. Application integration requires a separate reviewed and approved change after the standalone engine meets its full Definition of Done.

## Verified technical evidence

Workflow [#18](https://github.com/operaboys/Atlas-Prototype/actions/runs/41540399184), commit `3172ecb785a74bb6b71365fadbd856c9c462821b`, completed SUCCESS. Its uploaded instrumentation XML artifact (ID `13187475132`) was downloaded and inspected. It records 10 instrumentation tests, 0 failures, 0 errors, and 0 skipped.

Verified tests include:

- `SqlCipherByteArrayAttachInstrumentedTest.boundByteArrayPassphraseExportsPlaintextAndReopensWithSameBytes`: bound byte-array passphrase ATTACH, export, DETACH, and reopen with the same 32-byte array.
- `EncryptedRoomStagingInstrumentedTest.encryptedRoomStagingOpensAndMigratesLegacyV1FixtureToV2`: isolated encrypted Room staging, v1→v2 migration, preservation of the legacy execution row, creation of `execution_events` and its unique index.
- Passphrase lifecycle, wrong-passphrase, Keystore wrap/unwrap/tamper/missing-metadata, and eight-provider concurrency coverage in the same workflow chain.

**Qualification:** the Room staging test uses a test-only XOR protector, not production cryptography. These tests prove the tested passphrase handoff and SQLCipher/Room behavior in disposable fixtures. They do not prove production key-protection security or implement the standalone migration engine.

## Remaining verification before engine acceptance

- [x] Existing 32-byte passphrase mode through `SupportOpenHelperFactory`, including create/reopen/wrong-passphrase behavior in the isolated test suite.
- [x] Bound byte-array ATTACH → export → DETACH → reopen with the same passphrase (workflow #18).
- [x] Isolated encrypted Room staging and v1→v2 fixture migration (workflow #18; test-only protector qualification applies).
- [x] Passphrase buffer lifecycle and failure-path cleanup coverage within PR #4/#5 test scope (workflows #17/#18).
- [ ] Android 15 target-filesystem test for same-directory replacement and parent-directory fsync, including interruption around both operations.
- [ ] WAL/rollback-journal snapshot behavior with the source fully quiesced.
- [ ] Complete source metadata inventory and preservation contract.
- [ ] Bounded-memory exact row-multiset verifier, including duplicates and large BLOBs.
- [ ] Full migration state machine, durable journal, backup/restore policy, and crash-recovery matrix.
- [ ] Standalone engine fault-injection and device acceptance; no active-database integration is implied by these checks.

## Consequences and safety boundary

- The provider's existing 32-byte passphrase remains the only SQLCipher key input for this path.
- Passphrase material, wrapped values, IVs, and plaintext row data must never enter logs or the migration journal.
- The plaintext source remains authoritative until the full migration/recovery acceptance gate passes.
- A successful isolated staging test is not evidence that the production database has been encrypted or migrated.
- This ADR does not authorize production integration, active database-path changes, destructive migration, or plaintext-source deletion.

## Decision history

Earlier draft text proposed an alternate key representation and separate compatibility tests. That proposal is **SUPERSEDED**. It is retained here only to explain why the final contract is explicit: Atlas preserves the current 32-byte passphrase-mode array directly. The superseded proposal is not an implementation option and must not be revived.
