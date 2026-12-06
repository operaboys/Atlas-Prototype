# G2 — Isolated persistence boundary and recovery contract

Status: Isolated G2 Room database/repository and persistence tests are implemented on `g2/createdirectory-isolated-persistence`. G2 startup recovery and phase-level recovery evidence are NOT implemented. The G2 database is not opened by the application.
Current branch baseline before this documentation-only update: `a21ac2ad24535fe855fcb5746069d6a57b6e2f2e`.
Related: G2 asynchronous execution design; G2 Test Card; accepted callback/recovery contracts (2026-12-06).

## 1. Current implementation — verified in source

The isolated G2 persistence boundary consists of:
- `AtlasG2ExecutionDatabase`, with database name `atlas-g2-executions.db`;
- `RoomG2DirectoryExecutionRepository`;
- the existing `DirectoryExecutionEntity` and `DirectoryExecutionDao` reused by the G2 database;
- generated Room schema version 1;
- `AtlasG2ExecutionDatabaseTest`.

The database class comment explicitly says this database is not opened by the application in this stage. The repository is constructed from `AtlasG2ExecutionDatabase`, not `AtlasExecutionDatabase`.

The current entity stores execution ID, overall status, request snapshot and existing result/error fields. It does NOT store per-phase dispatch intent, expected phase, or resultDirectoryId. The DAO's unfinished query returns PREPARED, DISPATCHED and UNKNOWN records; this is a query capability, not a startup recovery process.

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

This is unit/persistence CI evidence only. It does not prove application startup recovery, Termux dispatch, callback correlation, exact-target verification, or device acceptance.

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
- No phase-level durable dispatch-intent fields or phase/result-directory registration API.
- No G2 callback receiver integration or full tuple validation.
- No Termux RUN_COMMAND adapter.
- No exact-target verifier.
- No automatic retry or WorkManager dispatch.
- No device acceptance evidence.

The presence of `getUnfinished()` does not mean recovery runs at startup. It only exposes records in recoverable states to a future, explicitly scoped recovery component.

## 5. Historical clarification — superseded G2 attribution

An earlier version of this document described startup recovery through `atlas-executions.db`, an application-owned active database, and cited workflow run `41205708764`. Those statements describe the earlier active Prototype persistence/recovery path and its historical test evidence. They are NOT evidence that G2 uses that database or that G2 startup recovery is implemented.

For G2, the governing implementation is the isolated `atlas-g2-executions.db` boundary described above. The active database and its bootstrap/recovery behavior are excluded from this G2 scope. The historical run `41205708764` is retained only as historical evidence for its original path; it is not a G2 acceptance run.

## 6. Next gated work

1. Extend only the isolated G2 persistence model to durably register phase intent, expected phase and resultDirectoryId.
2. Test registration-before-dispatch ordering, duplicate/stale callback rejection, revision conflicts and restart classification.
3. Design recovery over known G2 execution IDs and exact result directories, without redispatch or broad scans.
4. Review the adapter/receiver and exact-target verification design.
5. Obtain separate explicit approval before Application/bootstrap wiring, Manifest/runtime integration or any device-side Termux dispatch.

No active database, Journal, Logger, schema, migration, bootstrap, user data, workflow trigger, or device state is changed by this document.

End.
