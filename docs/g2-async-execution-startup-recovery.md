# G2 — Isolated persistence boundary and recovery contract

Status: Isolated G2 Room database/repository includes schema v2 phase-intent persistence, callback tuple/action acceptance and explicit phase-result resolution. The 1→2 migration and tests passed the manual `domain-tests` workflow on branch head `0803d6513c8ce8989553c30448570a9d5d01de2e`; generated Room schema v2 was reviewed and committed at `26c4ebc4acdc8c4397836e4cf451a6613a41aa6e`. G2 startup recovery and receiver/Termux integration are NOT implemented. The G2 database is not opened by the application.
G2 phase-persistence code/test commit: `91eb788da0ade6ecac2ccad551bf8ce460a9e195`. CI evidence is run [47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886), job `domain-tests`, `gradle --no-daemon testDebugUnitTest`, `BUILD SUCCESSFUL`; artifact `room-schema-v2`, ID `16012175585`, SHA-256 `408eabe2edbd80f53aa6cb7e3081574cc611dceae4c39a315c0d387c53849f9d`.
Related: G2 asynchronous execution design; G2 Test Card; accepted callback/recovery contracts (2026-12-06).

## 1. Current implementation — verified in source

The isolated G2 persistence boundary consists of:
- `AtlasG2ExecutionDatabase`, with database name `atlas-g2-executions.db`;
- `RoomG2DirectoryExecutionRepository`;
- the existing `DirectoryExecutionEntity` and `DirectoryExecutionDao` reused unchanged by the G2 database;
- a separate `G2DirectoryExecutionPhaseEntity` and DAO for per-phase intent/correlation metadata;
- Room schema version 2 and explicit migration 1→2;
- `AtlasG2ExecutionDatabaseTest` and `G2PhaseIntentPersistenceTest`.

The database class comment explicitly says this database is not opened by the application in this stage. The repository is constructed from `AtlasG2ExecutionDatabase`, not `AtlasExecutionDatabase`.

The original execution entity stores execution ID, overall status, request snapshot and existing result/error fields and remains unchanged. The new G2-only phase table stores phase sequence, resultDirectoryId, expected action, durable intent timestamp, callback-accepted timestamp and phase-result-resolved timestamp. Registration and callback acceptance are transactional; next-phase registration is blocked until the previous phase result is explicitly resolved. The DAO's unfinished query still returns PREPARED, DISPATCHED and UNKNOWN records; this is a query capability, not a startup recovery process.

## 2. Verified test scope and CI evidence

The G2 persistence tests cover:
- insert/read and request snapshot round-trip;
- duplicate insert rejection;
- revision-guarded update and stale-writer rejection;
- unfinished-state query for PREPARED, DISPATCHED and UNKNOWN;
- physical independence between a G2 database instance and a separately opened active-database test instance;
- record durability across G2 database close/reopen.

GitHub Actions evidence:
- Workflow run: [47694739528](https://github.com/operaboys/Atlas-Prototype/actions/runs/47694739528)
- Job: `domain-tests`, completed successfully.
- Command: `gradle --no-daemon testDebugUnitTest`; result: `BUILD SUCCESSFUL`.
- Code/test commit: `a558b711efbcdf56956b038e03788e8c95a7cfe8`.
- Follow-up schema commit: `a21ac2ad24535fe855fcb5746069d6a57b6e2f2e`; it was not independently rebuilt.
- Artifact: `room-schema-v1`, artifact ID `16006063709`.

This is historical unit/persistence CI evidence for schema v1 only. Current Phase B CI evidence is run [47707111886](https://github.com/operaboys/Atlas-Prototype/actions/runs/47707111886) on branch head `0803d6513c8ce8989553c30448570a9d5d01de2e`, job `domain-tests`, with `BUILD SUCCESSFUL`. The generated artifact `room-schema-v2` (ID `16012175585`) was reviewed: G2 schema version 2 contains the new `g2_directory_execution_phases` table, its composite primary key and unique per-execution sequence/resultDirectoryId indices; the existing `directory_executions` table is unchanged. The artifact also includes `AtlasExecutionDatabase/1.json` at schema version 1. This remains unit/persistence and migration evidence only; it does not prove Application startup recovery, receiver integration, Termux dispatch, exact-target verification, or device acceptance.

## 3. Accepted G2 recovery contract — design decision, not implementation

- G2 unresolved execution recovery may read only `atlas-g2-executions.db`.
- The active `atlas-executions.db` remains outside this G2 gate. No G2 repository is to be wired to the active database.
- Each phase's dispatch intent, expected phase and resultDirectoryId must be durably recorded before IPC.
- A restart before a durable dispatch intent may be classified `NOT_STARTED`.
- A restart after durable intent, or whenever RUN_COMMAND may have been sent, must conservatively remain `UNKNOWN` until correlated evidence resolves it.
- Startup reconciliation may inspect only evidence for a known execution and the exact result directory registered for that phase.
- No new RUN_COMMAND, automatic retry, broad filesystem/result scan, or cleanup is allowed during recovery.
- Target directory existence after callback loss does not prove that this execution created it. Without valid correlated result and attribution, preserve `UNKNOWN`.

## 4. Not implemented — explicit boundary

- No G2 startup recovery coordinator or Application startup hook.
- No G2 callback receiver integration; the current full-tuple/action validation exists only as a persistence API and is not wired to Android callbacks.
- No Termux RUN_COMMAND adapter.
- No exact-target verifier.
- No automatic retry or WorkManager dispatch.
- No device acceptance evidence.

The presence of `getUnfinished()` does not mean recovery runs at startup. It only exposes records in recoverable states to a future, explicitly scoped recovery component.

## 5. Historical clarification — superseded G2 attribution

An earlier version of this document described startup recovery through `atlas-executions.db`, an application-owned active database, and cited workflow run `41205708764`. Those statements describe the earlier active Prototype persistence/recovery path and its historical test evidence. They are NOT evidence that G2 uses that database or that G2 startup recovery is implemented.

For G2, the governing implementation is the isolated `atlas-g2-executions.db` boundary described above. The active database and its bootstrap/recovery behavior are excluded from this G2 scope. The historical run `41205708764` is retained only as historical evidence for its original path; it is not a G2 acceptance run.

## 6. Next gated work

1. Extend only the isolated G2 persistence model to durably register phase intent, expected phase and resultDirectoryId. — IMPLEMENTED; CI PASS in run #47707111886.
2. Test registration-before-dispatch ordering, duplicate/stale callback rejection, phase-result gating and v1→v2 migration. — IMPLEMENTED; CI PASS in run #47707111886.
3. Design recovery over known G2 execution IDs and exact result directories, without redispatch or broad scans.
4. Review the adapter/receiver and exact-target verification design.
5. Obtain separate explicit approval before Application/bootstrap wiring, Manifest/runtime integration or any device-side Termux dispatch.

No active database, Journal, Logger, schema, migration, bootstrap, user data, workflow trigger, or device state is changed by this document.

End.
