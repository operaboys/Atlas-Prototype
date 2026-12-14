# G2 — Isolated persistence boundary and recovery contract

C2-C unit/Robolectric CI: PASS — manual run [49390548307](https://github.com/operaboys/Atlas-Prototype/actions/runs/49390548307), event `workflow_dispatch`, exact tested branch HEAD `64662251dc6ebee8e13eebb01981e00a79890bb7`, job `domain-tests`. Logs confirm KSP, Kotlin/Java production compile, test KSP/compile and `testDebugUnitTest`; Gradle reported `BUILD SUCCESSFUL` (25 actionable tasks). `room-schema-v2` artifact ID `16809825483`, SHA-256 `6cde7d61cb1f0a41f2e245fd73af2ced3f8ea44c3fa9d98c0013dd3cde96367c`. This validates the C2-C source/tests at code-under-test SHA `74e19d0f1696a85feecd855141a89731ac172ccf`; GitHub compare confirms all commits after the tested HEAD are documentation-only; their aggregate diff touches only these four G2 documentation files, with no source or test changes. It does not establish live SAF-provider behavior, actual G2 RUN_COMMAND dispatch, mutating CREATE, APK/device acceptance.

Status: C2-C runtime wiring is source-implemented and exact-branch-head manual unit CI is PASS. G2 startup recovery now runs from the isolated G2 database before the Android callback dispatcher is installed. No G2 RUN_COMMAND or CREATE is dispatched; device execution remains NOT READY.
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

C2-A adds `G2AndroidRunCommandTransport` and its Android package/service/permission/version preflight. C2-B adds the production callback PendingIntent factory, Android G2 BroadcastReceiver/Manifest registration, exact SAF result-directory access and process-local timeout controller. C2-C adds `G2RuntimeGraph`, G2-only Application startup/recovery wiring, callback dispatcher installation after recovery, shared timeout-controller injection and read-only MainActivity status. The phase-advancement gate remains closed; no G2 Termux dispatch occurs.

The G2 database is opened only by `G2RuntimeGraph` through `atlas-g2-executions.db`; the repository and recovery coordinator are constructed from the G2-specific store, never `AtlasExecutionDatabase`. The active database/bootstrap path remains unchanged.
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

C1 implements the recovery logic as an isolated coordinator and unit-tested core. C2-C now connects it to the Application lifecycle through `G2RuntimeGraph`; recovery completes before the callback dispatcher becomes available.
## 4. Current runtime wiring and explicit boundary

- `AtlasPrototypeApplication` starts `G2RuntimeGraph` independently of the legacy execution database recovery.
- `G2RuntimeGraph` opens only `atlas-g2-executions.db` with the explicit G2 migration; it never receives or opens `AtlasExecutionDatabase`.
- Startup recovery reads only the G2 store and exact registered phase result directories. The Android callback dispatcher is installed only after recovery completes successfully; on initialization/recovery failure it remains unavailable and runtime status is BLOCKED.
- One `G2AndroidPhaseTimeoutController` instance is injected into both `G2TermuxCreateDirectoryAdapter` and `G2TermuxCallbackReceiver`.
- MainActivity displays read-only G2 runtime/recovery readiness. The CreateDirectory demo remains Fake; no G2 submission button or initial dispatch path is wired.
- Phase advancement is deliberately disabled in C2-C. If a valid late callback would require another phase, the callback is resolved only as far as the accepted evidence permits, the execution becomes UNKNOWN, and the receiver reports `ADVANCEMENT_BLOCKED`. It does not dispatch the next phase.
- C2-C source commits are `1c2c462e23d491340dd24f58c9b1c3225c5386df` and `83a7a2a5f4da8a45ff7559a3c43fd219569fcfd5`; exact-branch-head manual unit CI is PASS.
- No actual G2 RUN_COMMAND, mutating CREATE, live SAF-provider test, APK/device acceptance, PR or merge is claimed. Device execution remains a separate safety gate.
## 5. Historical clarification — superseded G2 attribution

An earlier version of this document described startup recovery through `atlas-executions.db`, an application-owned active database, and cited workflow run `41205708764`. Those statements describe the earlier active Prototype persistence/recovery path and its historical test evidence. They are NOT evidence that G2 uses that database or that G2 startup recovery is implemented.

For G2, the governing implementation is the isolated `atlas-g2-executions.db` boundary described above. The active database and its bootstrap/recovery behavior are excluded from this G2 scope. The historical run `41205708764` is retained only as historical evidence for its original path; it is not a G2 acceptance run.

## 6. Next gated work

1. C2-C unit/Robolectric CI is PASS in [run #49390548307](https://github.com/operaboys/Atlas-Prototype/actions/runs/49390548307) on exact branch HEAD `64662251dc6ebee8e13eebb01981e00a79890bb7`; the code-under-test SHA is `74e19d0f1696a85feecd855141a89731ac172ccf`.
2. Inspect the exact run SHA, `domain-tests` job, KSP/compile/test logs and Room schema artifact; record only the tests that actually ran.
3. If CI passes, review runtime initialization, callback gating and status UI before considering another gate.
4. Actual Termux dispatch and mutating CREATE require a separate device safety plan, explicit approval and the complete Test Card. No device action is authorized by C2-C.
5. No PR or merge is created by this milestone; merge still requires separate explicit approval.

No active database, Journal, Logger, schema, migration, bootstrap, user data, workflow trigger, or device state is changed by this document.

End.