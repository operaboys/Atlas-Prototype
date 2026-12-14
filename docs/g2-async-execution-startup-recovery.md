# G2 — Isolated persistence boundary and recovery contract

Current exact-HEAD SAF hardening CI: PASS — manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301), event `workflow_dispatch`, branch `g2/createdirectory-isolated-persistence`, SHA `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`, job `domain-tests`. The log shows `kspDebugKotlin`, production Kotlin/Java compilation, `kspDebugUnitTestKotlin`, `compileDebugUnitTestKotlin`, and `testDebugUnitTest` completed with `BUILD SUCCESSFUL`. Artifact `room-schema-v2` ID `16804223326`, SHA-256 `2f87d1ef8da50174a93b3d8ab3928ebe812220ee512e17675c41448e50779f5a`. This is unit-CI only; no live SAF provider, real Termux RUN_COMMAND dispatch, Application/UI/startup wiring, or device acceptance is established.

Status: G2 Phase B persistence and C1 recovery/callback/parser cores are implemented; C2-A transport and the pre-hardening C2-B Android callback/SAF/timeout baseline are committed and passed unit CI. The pre-hardening C2-B baseline passed the existing manual G2 Domain Tests run [49369193281](https://github.com/operaboys/Atlas-Prototype/actions/runs/49369193281) on exact branch HEAD `e7a3979426f3182cf4a4ec8a59189b59f7874792` (event `workflow_dispatch`, job `domain-tests`, `BUILD SUCCESSFUL`). Artifact `room-schema-v2` ID `16797798148`, digest `sha256:65e7bf44eceb3fad4e5708284b13815bb58ecc5c347028c7d801cbd14109c848` was uploaded. This is unit-CI evidence only; it does not prove Application/UI/startup wiring, actual Termux RUN_COMMAND dispatch, or device acceptance. The G2 database and recovery coordinator are still not opened/wired by Application. No real Termux dispatch, startup hook or UI wiring exists.
SAF hardening CI evidence (2026-12-14): manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact branch HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5` (event `workflow_dispatch`, job `domain-tests`, attempt 1) completed successfully. Logs confirm KSP, Kotlin/Java main and unit-test compilation, and `testDebugUnitTest` all completed; Gradle reported `BUILD SUCCESSFUL` (25 actionable tasks). Artifact `room-schema-v2` ID `16804223326`, size 4,965 bytes, SHA-256 `2f87d1ef8da50174a93b3d8ab3928ebe812220ee512e17675c41448e50779f5a` was uploaded. This validates the SAF hardening unit/Robolectric test suite on this exact SHA; it is not live SAF-provider or device acceptance and does not prove real Termux RUN_COMMAND dispatch, Application/UI/startup wiring, or C2-C integration.

Current SAF hardening follow-up (2026-12-14): commits `3b0f733f88bebb680cb73d777c7ddcc372768d61` and `15a88cf62fb646b354761db3cedf74e89a84b4a7` add tri-state exact-document lookup. The selected parent must first be confirmed as an existing directory; the exact target is created only after its query returns the explicit `FileNotFoundException` not-found signal (`DEFINITIVELY_MISSING`). Null cursor, empty/malformed/multi-row cursor, and provider/security errors are `UNKNOWN` and must not create anything. Source commit: `3b0f733f88bebb680cb73d777c7ddcc372768d61`; test commit: `15a88cf62fb646b354761db3cedf74e89a84b4a7`. The current branch tip contains these source/test commits; CI for this follow-up passed in manual run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on exact HEAD `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`; see current evidence below. Earlier run #49369193281 validates pre-hardening SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792` only. These are Robolectric/unit tests with injected SAF operations, not live-provider or device acceptance. Application wiring and actual Termux dispatch remain out of scope.

Related: G2 asynchronous execution design; G2 Test Card; accepted callback/recovery contracts (2026-12-06).

## 1. Current implementation — verified in source

The isolated G2 persistence boundary consists of:
- `AtlasG2ExecutionDatabase`, database name `atlas-g2-executions.db`, schema version 2;
- `RoomG2DirectoryExecutionRepository`;
- the existing `DirectoryExecutionEntity` and `DirectoryExecutionDao`, reused unchanged inside the G2-only database;
- separate `G2DirectoryExecutionPhaseEntity` and DAO for per-phase intent/correlation metadata;
- explicit Room migration 1→2.

C1 source-level cores now include:
- `G2TermuxCreateDirectoryAdapter`, which builds only the fixed `PARENT_PREFLIGHT → CREATE → VERIFY` command sequence;
- `G2TermuxCallbackReceiver`, which validates action, executionId, phase, resultDirectoryId and persisted expected phase before timeout cancellation or result access;
- `G2TermuxResultParser` and `G2RegisteredResultDirectoryResolver`, which validate the marker and read only the exact registered result directory;
- `G2StartupRecoveryCoordinator`, which reads only the G2 store and exact registered phase directory, never redispatches, retries, scans broadly or cleans up.

C2-A adds `G2AndroidRunCommandTransport` and its Android package/service/permission/version preflight. C2-B adds the production callback PendingIntent factory, Android G2 BroadcastReceiver/Manifest registration, exact SAF result-directory access and process-local timeout controller. No Application wiring or real Termux dispatch has occurred.

The database class comment explicitly says the G2 database is not opened by the application. The repository and recovery coordinator are constructed only from the G2-specific store, not `AtlasExecutionDatabase`.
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

## 3. Accepted G2 recovery contract — design decision plus C1 core

- G2 unresolved execution recovery may read only `atlas-g2-executions.db`.
- The active `atlas-executions.db` remains outside this G2 gate. No G2 repository is wired to the active database.
- Each phase's dispatch intent, expected phase and resultDirectoryId are durably recorded before IPC. C2-A now performs local transport preflight and callback-resource preparation before writing that intent.
- A restart before a durable dispatch intent may be classified `NOT_STARTED`.
- A restart after durable intent, or whenever RUN_COMMAND may have been sent, must conservatively remain `UNKNOWN` until correlated evidence resolves it.
- C1 startup reconciliation inspects only evidence for a known execution and the exact result directory registered for that phase.
- No new RUN_COMMAND, automatic retry, broad filesystem/result scan, or cleanup is allowed during recovery.
- Target directory existence after callback loss does not prove that this execution created it. Without valid correlated result and attribution, preserve `UNKNOWN`.

C1 implements this recovery logic as an isolated coordinator and unit-tested core. It is not connected to the Android Application startup lifecycle.
## 4. Not implemented — explicit boundary

- No Application startup hook opens `atlas-g2-executions.db` or invokes `G2StartupRecoveryCoordinator`.
- C2-B implements the Android G2 `BroadcastReceiver` and Manifest registration; it delegates to the C1 callback core. The application-scoped dispatcher factory remains intentionally uninstalled until C2-C.
- C2-B implements the production G2 PendingIntent factory with an explicit receiver target, tuple-specific identity, `FLAG_MUTABLE` for Termux result fill-in, and `FLAG_ONE_SHOT` against replay.
- C2-B implements exact SAF per-phase directory allocation and marker-only reads without broad enumeration, plus a process-local timeout controller. The adapter arms timeout after durable intent and before IPC; C2-C must inject the real controller (the isolated adapter default remains no-op).
- No MainActivity/UI wiring for pending, unknown or reconciled G2 outcomes.
- No app-triggered Termux RUN_COMMAND dispatch, APK/device acceptance or real filesystem evidence for C1/C2-A.

The presence of the coordinator and `getUnfinished()` does not mean recovery runs at startup. It is an isolated core awaiting C2-C wiring under a separate gate.
## 5. Historical clarification — superseded G2 attribution

An earlier version of this document described startup recovery through `atlas-executions.db`, an application-owned active database, and cited workflow run `41205708764`. Those statements describe the earlier active Prototype persistence/recovery path and its historical test evidence. They are NOT evidence that G2 uses that database or that G2 startup recovery is implemented.

For G2, the governing implementation is the isolated `atlas-g2-executions.db` boundary described above. The active database and its bootstrap/recovery behavior are excluded from this G2 scope. The historical run `41205708764` is retained only as historical evidence for its original path; it is not a G2 acceptance run.

## 6. Next gated work

1. Manual run `49369193281` validates the pre-hardening C2-B baseline on exact SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792`; it does not cover the current branch tip containing SAF source/test commits `3b0f733` and `15a88cf`, runtime wiring, real Termux dispatch or device acceptance.
2. The pre-hardening C2-B implementation baseline and its unit CI are complete on exact SHA `e7a3979426f3182cf4a4ec8a59189b59f7874792`; current SAF tri-state hardening passed exact-HEAD manual unit CI in run [49381600301](https://github.com/operaboys/Atlas-Prototype/actions/runs/49381600301) on SHA `42f3ae735ed42f7b3678e80586e36ecdfa4956f5`. This does not establish live-provider or device acceptance. Do not patch the legacy receiver. C2-C remains a separate approval gate for Application/startup/UI wiring.
3. C2-C, under its own approval, wires only the isolated G2 database/repository/recovery into Application startup and the G2 UI path. The active database and legacy bootstrap remain unchanged.
4. Device dispatch and mutating CREATE remain a separate safety gate after A/B/C CI and integration checks; the disposable fixture and complete Test Card must be reviewed before dispatch.
5. No PR or merge is created by this milestone; merge still requires separate explicit approval.
No active database, Journal, Logger, schema, migration, bootstrap, user data, workflow trigger, or device state is changed by this document.

End.
