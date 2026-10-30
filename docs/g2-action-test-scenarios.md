# G2 — Measurable Action Test Scenarios

Status: **TEST DESIGN DRAFT — review required; no implementation**
Workspace: `operaboys/Atlas-Prototype`, branch `main`.
Companion design: `g2-action-contract-design.md`.
Canonical gate: `Project-Atlas/canonical/09_Validation_Gates.md`, G2; roadmap: `canonical/11_Roadmap_Sprints.md`.

## 1. Purpose

Turn the candidate Action contract into observable tests before Kotlin interfaces or implementation are written. A test passes only when its stated evidence is captured. A successful APK build or a visually plausible UI state is not sufficient evidence.

## 2. Shared test fixture and evidence

### 2.1 Controlled fixture

Use a dedicated disposable test area, never a user Project or personal data. Prepare:
- one existing writable parent location;
- one absent child directory name;
- one pre-existing directory and one pre-existing file for conflict tests;
- one known small text payload with a fixed UTF-8 byte count;
- one known executable available in the selected execution environment, plus one deliberately nonexistent executable;
- one valid and one deliberately stale/inaccessible location reference;
- a fake adapter capable of deterministic Accepted, Rejected, Success, Failure, Cancelled and Unknown outcomes.

The exact Android/Termux path and SAF URI are device fixture values, not hard-coded contract fields.

### 2.2 Required evidence for every case

Record:
- test case ID and Action type/version;
- unique executionId;
- explicit input and resolved context references (redact content/secrets);
- context provenance (explicit or active-context resolution);
- validation outcome and whether dispatch occurred;
- selected adapter identity;
- lifecycle transitions with monotonic ordering and timestamps;
- structured ActionResult and structured error, if any;
- postcondition check performed independently of the UI;
- bounded, redacted diagnostics.

Never log secret environment values or full private file content. A missing callback is not proof that execution failed.

## 3. Cross-cutting contract tests

| ID | Scenario | Expected observable result | Pass condition |
|---|---|---|---|
| G2-C01 | Unique invocation | Two invocations of same Action get distinct executionIds | IDs differ; each result correlates to its own request |
| G2-C02 | Stable semantic identity | Change adapter/backend while Action type/input contract remains same | actionType/actionVersion do not encode adapter or UI screen |
| G2-C03 | UI boundary | Inspect dependency/call graph for UI layer | UI has no direct Termux Intent, PendingIntent or backend invocation |
| G2-C04 | Fake adapter success | Fake returns deterministic success | ActionResult is structured and UI renders semantic result |
| G2-C05 | Validation rejection | Invalid input is submitted | Validation error returned; adapter dispatch count remains zero |
| G2-C06 | Adapter rejection | Valid request, adapter refuses before dispatch | Outcome identifies not-dispatched; not misreported as process Failure |
| G2-C07 | Runtime failure | Adapter accepts, backend returns a known failure | Failure includes semantic category and bounded diagnostics |
| G2-C08 | Unknown outcome | Adapter accepts, then result channel is deliberately lost | Status becomes Unknown unless independent evidence resolves it |
| G2-C09 | Timeout | Deadline elapses while backend outcome is not known | Timeout does not automatically become Failure or Cancelled |
| G2-C10 | Cancellation race | Request cancellation before, during and after completion | Cancelled only when stop semantics are confirmed; otherwise truthful Running/Unknown/terminal state |
| G2-C11 | Context provenance | Supply location explicitly, then resolve it from active context | Provenance distinguishes the two routes |
| G2-C12 | Ambiguous context | Two candidate locations match and no selection is provided | User clarification required; no dispatch |
| G2-C13 | Stale/inaccessible context | Required reference is revoked or no longer resolves | Structured pre-dispatch failure; no dispatch |
| G2-C14 | Capability unavailable | Required capability is declared but unavailable at runtime | Validation blocks dispatch and reports unavailable capability |
| G2-C15 | Redaction | Inputs contain a sentinel secret | Secret absent from logs, events, errors and default result output |
| G2-C16 | Correlation | Deliver delayed/out-of-order events for two executions | Events/results attach only to matching executionId |

## 4. Action-specific scenarios

### 4.1 CreateDirectory

Fixture: existing writable parent; absent target; existing target; inaccessible parent.

| ID | Scenario | Expected result | Independent postcondition / pass condition |
|---|---|---|---|
| CD-01 | Create absent child | Success | Target exists as a directory at the resolved typed location |
| CD-02 | Invalid name/path | Validation failure | Adapter dispatch count is zero; no filesystem change |
| CD-03 | Parent missing | Precondition failure | No target created; no dispatch if parent check is pre-dispatch |
| CD-04 | Parent inaccessible / permission revoked | Permission or filesystem failure | No false Success; diagnostics identify permission/access category |
| CD-05 | Target already exists, create-only policy | Conflict | Existing target unchanged |
| CD-06 | Target exists, explicit idempotent policy if supported | Result reflects already-exists semantics | No unrelated resource modified; policy explicitly represented |
| CD-07 | Two concurrent creates for same target | One deterministic success and one conflict, or documented serialized outcome | No duplicate/corrupt resource; both executionIds have truthful results |
| CD-08 | Backend result lost after dispatch | Unknown until reconciled | Independent filesystem check determines whether target exists; reconciliation does not blindly repeat create |
| CD-09 | Location kinds | Run against each supported location kind separately | Correct backend selected; Path and DocumentUri are not conflated |

Do not assume that a generic create operation is cancellable after dispatch. If the backend cannot guarantee cancellation, report that limitation.

### 4.2 WriteFile

Fixture: writable destination; known small payload; existing file; inaccessible destination; optionally a constrained/fault-injected storage target.

| ID | Scenario | Expected result | Independent postcondition / pass condition |
|---|---|---|---|
| WF-01 | Create new file | Success | File exists and byte count/hash matches expected payload |
| WF-02 | Create-only with existing file | Conflict | Original bytes unchanged |
| WF-03 | Replace with explicit replace policy | Success | New content matches expected bytes; replacement semantics documented |
| WF-04 | Invalid destination/content reference | Validation failure | No dispatch and no file mutation |
| WF-05 | Permission revoked before write | Permission failure | No false Success; existing content unchanged |
| WF-06 | Partial write / injected I/O failure | Failure or Unknown according to evidence | Partial state is detected and represented; no claim of atomicity without proof |
| WF-07 | Payload exceeds declared limit | Validation failure or explicit supported streaming path | Limit enforced before dispatch or streaming contract observed |
| WF-08 | Result channel lost after write dispatch | Unknown, then reconcile | Inspect file metadata/content independently; never blindly retry replace |
| WF-09 | Concurrent writes to same target | Conflict/serialization per declared policy | No interleaved or silently corrupted content |
| WF-10 | Location kinds | Run separately for each supported location kind | Correct adapter selected and content verified |

Atomic replacement, durability after power loss, and cancellation guarantees are not presumed by these tests; they require separately defined criteria if claimed.

### 4.3 RunCommand

Fixture: known executable, nonexistent executable, controlled working directory, bounded output, short deterministic commands.

| ID | Scenario | Expected result | Independent postcondition / pass condition |
|---|---|---|---|
| RC-01 | Known executable, exit 0 | Success | Exit status known as 0; bounded stdout/stderr mapped correctly |
| RC-02 | Known executable, non-zero exit | Process Failure | Exact exit status preserved; not confused with adapter/internal error |
| RC-03 | Executable missing | Validation or ToolMissing outcome depending on where discovered | No false Running/Success; stage of detection recorded |
| RC-04 | Working location inaccessible | Pre-dispatch context/validation failure where detectable | Dispatch count zero if rejected before dispatch |
| RC-05 | Structured arguments with spaces/special characters | Arguments arrive as distinct intended values | No accidental shell interpolation or concatenation |
| RC-06 | Explicit shell invocation | Shell semantics only when explicitly requested | No untrusted value concatenated into shell source |
| RC-07 | Output limit reached | Truncated/omitted output explicitly indicated | Memory/output bounds enforced; semantic exit result remains accurate |
| RC-08 | Timeout while process may continue | Unknown or Running according to evidence | Timeout not mislabeled as process termination |
| RC-09 | Cancellation request | Cancelled only after confirmed stop | Verify process termination independently; otherwise Unknown |
| RC-10 | Callback/result channel lost | Unknown, then recover if backend supports reconciliation | Result correlated by executionId; no duplicate process launch |
| RC-11 | Atlas process restart | Reconcile persisted/backend result if mechanism supports it | No reliance on in-memory UI state alone |
| RC-12 | Environment overrides | Only explicitly supplied overrides applied | Unspecified environment remains according to documented adapter policy; secrets redacted |

Interactive Terminal/PTY behavior is outside this RunCommand test set and must not be inferred from its results.

## 5. Required state-transition assertions

For every fake-adapter contract test, assert:
- no transition to Running before validation passes and dispatch is accepted;
- validation failure ends without backend dispatch;
- Success and Failure are terminal outcomes supported by evidence;
- Cancelled requires confirmed cancellation semantics;
- Unknown is available after dispatch when outcome cannot be established;
- late events cannot overwrite a newer terminal result without an explicit reconciliation rule;
- one execution's event cannot mutate another execution's state.

## 6. G2 exit evidence map

| Canonical G2 criterion | Required evidence |
|---|---|
| UI never directly executes transport | dependency/call graph audit plus UI-to-Action integration trace |
| Action identity explicit | unit test and device log showing type/version/executionId |
| Inputs validated | positive and negative validation cases for all three Actions |
| Result structured | success, failure and unknown result assertions |
| Error distinguishable | validation rejection, adapter rejection and runtime failure shown separately |
| Cancellation semantics known | per-Action cancellation tests; unsupported cancellation documented |
| Unknown representable | lost-result-channel test and recovery/reconciliation evidence |

All three Actions must have at least one successful real-device integration test and relevant negative tests. Fake-adapter tests alone do not satisfy device integration evidence.

## 7. Proposed execution order

1. Review and approve this test design; resolve any unsupported guarantee before implementation.
2. Implement contract/state tests against a fake adapter first.
3. Implement one vertical slice through UI → Action → validation → execution interface → fake adapter → structured result.
4. Audit UI dependency boundary.
5. Integrate one real adapter at a time, selecting backend per Action/location kind.
6. Execute device tests for CreateDirectory, WriteFile and RunCommand.
7. Collect evidence, record deviations and decide G2 pass/fail against canonical gate.

## 8. Explicit non-claims

Passing this test plan does not automatically establish:
- final Project/Workspace/Context/Location schemas;
- universal filesystem abstraction;
- atomic/durable writes across all providers;
- guaranteed process cancellation;
- interactive terminal/PTY correctness;
- final persistence/event/queue architecture;
- security certification or broad Android-version compatibility.

These require separate decisions and evidence.
