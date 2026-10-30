# G2 — Action Contract Design (Candidate)

Status: **DESIGN DRAFT — review required; no production API decision**  
Workspace: `operaboys/Atlas-Prototype`, branch `main`  
Canonical sources: `Project-Atlas/canonical/03_Action_Architecture.md`, `04_Termux_Integration.md`, `09_Validation_Gates.md`, and `11_Roadmap_Sprints.md`.

## 1. Purpose and boundary

Define a small, testable contract for the G2 vertical slice:

```text
UI → Intent → Action → Validation → Execution → Adapter → Backend
   → Result / Events → UI
```

This document translates the canonical conceptual model into a **prototype candidate**, not a final Kotlin API or a commitment to Termux RUN_COMMAND as the universal execution mechanism.

Core rule: **Action describes what Atlas is doing; Adapter describes how the environment performs it.**

## 2. Terms and ownership

| Concept | Meaning | Must not own |
|---|---|---|
| Intent | User's goal, before or during resolution | Transport details |
| Intent Resolution | Resolves ambiguity and gathers required information | Executing the operation |
| Action | One semantic operation with typed input and requirements | Compose state, shell syntax, Termux Intent |
| ExecutionContext | Explicit snapshot of relevant project/workspace/environment/session context | Hidden UI navigation state |
| Capability | A required system ability, with current availability evaluated separately | Action orchestration |
| Validation | Checks input, context, capability availability, preconditions and authorization | UI-only correctness |
| Execution Request | Validated request handed to execution boundary | Backend-specific objects |
| Adapter | Maps a supported request to a concrete backend mechanism and normalizes its response | Product intent or UI |
| ActionResult | Semantic outcome, including uncertainty and diagnostics | Raw stdout as the entire meaning |
| Action Event | Observable lifecycle/progress/output event | A mirror of arbitrary raw output |

## 3. Candidate end-to-end flow

1. UI emits a user intent or invokes a resolved Action through a presentation-facing use case.
2. Intent Resolution obtains missing explicit input; it must ask rather than guess when context is ambiguous.
3. An Action instance is created with a unique execution identity and typed input.
4. Context is resolved into an explicit ExecutionContext snapshot.
5. Validation checks input correctness, context requirements, capabilities, runtime preconditions, risk/authorization and conflicts.
6. If validation fails, execution does not start; a structured validation failure is returned.
7. A valid request is submitted to an execution interface.
8. An Adapter selects and invokes a suitable mechanism. The Action contract does not know whether this is RUN_COMMAND, Android filesystem APIs, SAF, or another validated mechanism.
9. Adapter events and terminal outcome are normalized into Action Events and ActionResult.
10. Presentation maps semantic state/result to UI. UI does not parse shell output to determine whether the Action succeeded.

## 4. Action identity

Candidate identity fields:

- `actionType`: stable semantic identifier, e.g. `atlas.files.create-directory`.
- `actionVersion`: version of the semantic input/behavior contract.
- `executionId`: unique identifier for this particular invocation.

Rules:

- Identity is independent of command, executable, adapter and UI screen.
- A retry that may create a second side effect must not silently reuse an execution as if it were the original attempt.
- Correlation IDs may be added for parent/composite operations, but are not required to validate the first vertical slice.
- Namespace/version policy remains open; these strings are examples, not a registry decision.

## 5. Candidate ExecutionContext

Context must be explicit and typed, not inferred from current screen state at execution time.

Candidate fields (nullable unless required by a specific Action):

- `projectRef`: stable Project identity, if a Project is involved; **not** a root path.
- `workspaceRef`: workspace identity, if applicable.
- `workingLocation`: a typed location reference required by the Action; not automatically the Project root.
- `environmentRef`: selected execution environment/backend context.
- `sessionRef`: terminal/session context, only for session-bound operations.
- `origin`: interface/source that initiated the intent (GUI, palette, automation, etc.), for observability and policy.
- `requestedAt`: request timestamp.

Do not define the final Project, Workspace, Location or Environment schemas in G2; their canonical models belong to their respective architecture documents and later validation. Do not store secrets in context. Context resolution must fail explicitly when a required reference is missing, stale, inaccessible or ambiguous.

## 6. Candidate Action definition

Every Action definition should declare:

- semantic type and version
- typed input schema
- required capabilities
- required context fields
- preconditions and postconditions
- validation rules
- risk/destructive classification
- execution semantics and atomicity expectations
- result data contract
- relevant events/progress
- cancellation support and actual semantics
- timeout policy, if any
- retryability/idempotency characteristics
- recovery behavior, if genuinely supported

Not every field needs a global default. Unknown or unsupported semantics must remain explicit rather than being guessed.

## 7. Validation stages

Candidate stages, kept conceptually distinct:

1. **Input validation** — required values, syntax, ranges and internal consistency.
2. **Context validation** — required references exist, are current, unambiguous and accessible.
3. **Capability validation** — required capabilities exist and are available now; availability is not inferred from capability existence.
4. **Precondition validation** — runtime facts needed before the operation (e.g. destination conflict policy).
5. **Authorization/risk validation** — the user is authorized and any required confirmation has occurred.
6. **Dispatch readiness** — the chosen adapter can accept this request.

A failure at any pre-dispatch stage means the operation was not started. This must be distinguishable from a failure or unknown outcome after dispatch.

Validation must be repeated at the layer that owns the relevant truth; UI checks are advisory and cannot replace Action/domain validation or runtime checks.

## 8. Execution boundary and Adapter

Candidate boundary:

```text
Action / Use Case
      ↓ validated ExecutionRequest
Execution Interface
      ↓
Adapter
      ↓
Backend mechanism
```

Requirements:

- Domain-facing request/response types contain no Android `Intent`, `PendingIntent`, Termux class names, SAF cursor or Compose types.
- Adapter is replaceable in tests by a deterministic fake.
- Adapter reports whether dispatch was definitely not attempted, accepted/started, completed, or became uncertain where the mechanism permits that distinction.
- Adapter maps backend-specific errors to semantic categories while retaining bounded technical diagnostics.
- Backend choice is per capability/operation where necessary. Do not assume filesystem operations and process execution share one transport.
- RUN_COMMAND remains a candidate mechanism for suitable noninteractive process execution, not the Action abstraction itself.

## 9. Candidate lifecycle model

Canonical G2 states to exercise:

```text
Idle → Validating → Running → Success
                    ├──────→ Failure
                    ├──────→ Cancelled
                    └──────→ Unknown
```

Additional lifecycle detail may be represented internally or as events (Created, Validated, Queued, Progress, PartialSuccess, Warning, TimedOut). Do not inflate the first prototype state machine without a test need.

Semantics:

- **Idle**: no active invocation in this presentation scope.
- **Validating**: input/context/capability/preconditions/authorization are being checked.
- **Running**: dispatch has been accepted and execution is believed active.
- **Success**: postconditions/semantic success are supported by evidence.
- **Failure**: evidence establishes that the requested outcome was not achieved.
- **Cancelled**: cancellation completed according to the Action's documented semantics; a cancel request alone is not this state.
- **Unknown**: outcome cannot be established (e.g. process/app/channel loss after dispatch without a reliable result).

A timeout or lost callback must not automatically become Failure. It may lead to Unknown until reconciled. A non-zero process exit is execution evidence, but semantic success/failure still depends on the Action contract.

## 10. Candidate ActionResult

Conceptual shape:

```text
ActionResult
  executionId
  actionType
  actionVersion
  status
  data
  summary
  warnings[]
  error?
  output?
  diagnostics?
  startedAt?
  completedAt?
  metadata
```

Constraints:

- `status` uses the lifecycle outcome semantics above.
- `data` is typed semantic output, not a raw string.
- `summary` is concise human-readable meaning.
- `warnings` do not silently turn success into failure.
- `error` is structured and present when appropriate.
- `output` is optional, purpose-bound raw output where useful; it may be absent or truncated.
- `diagnostics` are technical, bounded and redacted; never log secrets by default.
- Missing evidence remains missing; do not invent exit codes, timestamps or completion.
- Exact serialization, Kotlin types and persistence format are deferred.

## 11. Candidate Error

Conceptual fields:

```text
ActionError
  category
  message
  userMessage
  technicalDetails?
  source
  recoverability
  retryability
```

Candidate categories from the canonical Action Architecture include:

```text
InvalidInput
PermissionDenied
CapabilityUnavailable
ToolMissing
NetworkFailure
FilesystemFailure
ProcessFailure
IntegrationFailure
Conflict
Cancelled
TimedOut
Unknown
```

This is a candidate taxonomy, not a closed enum. Preserve the original cause and adapter diagnostics when safe. A validation rejection must be distinguishable from an execution failure.

## 12. Cancellation, timeout, retry and recovery

These are separate concepts:

- **Cancel request**: asks the adapter/backend to stop; it is not proof that execution stopped.
- **Cancelled result**: only when the Action's stop semantics are confirmed.
- **Timeout**: a policy threshold elapsed; the operation may still be running or may have completed.
- **Unknown**: outcome cannot be determined.
- **Retry**: a new attempt; allowed only under an Action-aware policy that considers duplicate side effects and idempotency.
- **Recovery**: reconciliation or restoration of a safe state; not synonymous with retry or replay.

G2 must define and test cancellation semantics for the chosen three Actions. If a mechanism cannot actually stop an operation, report that limitation rather than advertising cancellation. For the initial test slice, destructive retry must never be automatic.

## 13. Candidate events

Semantic events may include:

- `ActionValidationStarted`
- `ActionValidationFailed`
- `ActionQueued`
- `ActionStarted`
- `ActionProgressUpdated`
- `ActionWarningRaised`
- `ActionOutputReceived` (only where output is intentionally collected)
- `ActionCancellationRequested`
- `ActionCompleted`
- `ActionFailed`
- `ActionCancelled`
- `ActionOutcomeUnknown`

Events carry `executionId`, action identity and event time, plus typed payload. They must not expose secrets or treat raw stdout as semantic progress. Progress is optional and must never be fabricated.

## 14. Three candidate Actions for G2

### 14.1 CreateDirectory

Semantic input:

- destination location reference
- directory name or target path relative to an authorized location
- conflict policy (must be explicit)

Required capability: Filesystem. Required context: a resolvable and authorized destination location.

Validation: valid name/path; destination parent exists and is accessible; conflict policy is explicit; target does not conflict unless the selected policy allows it.

Semantic result: created directory resource/reference and verified location. Do not define Project identity from this path.

Failure cases: invalid path, permission denied, parent missing, conflict, backend unavailable, postcondition not met.

Cancellation: directory creation is a short operation; cancellation may be unsupported once dispatched. Do not claim cancellation unless the adapter can guarantee it.

### 14.2 WriteFile

Semantic input:

- destination location reference
- content source/reference (not necessarily inline content)
- write mode (create-only, replace, or another explicit policy)
- encoding/metadata only where required

Required capability: Filesystem. Required context: authorized destination location.

Validation: destination and content source accessible; write mode explicit; overwrite/conflict policy explicit; size/encoding constraints checked where applicable.

Semantic result: written resource/reference plus verified byte count or other meaningful metadata. Do not return private content by default.

Failure cases: invalid destination, permission denied, conflict, storage full, partial write, backend unavailable, verification failure.

Atomicity: do not assume atomic replacement. The selected mechanism's behavior must be tested. Partial write must be representable.

Cancellation: if interruption can leave partial content, report partial/unknown state accurately and define cleanup/reconciliation.

### 14.3 RunCommand

Semantic input:

- executable reference/name
- structured argument list
- optional working-location reference
- explicit environment overrides (not wholesale environment replacement)
- stdin source when needed
- output collection policy
- timeout policy

Required capabilities: Process; additional capabilities such as Filesystem or Network only when the command semantics require them. Required context: execution environment and, when applicable, working location.

Validation: executable availability; argument/input constraints; working location accessible; environment overrides safe; permission and risk checks; output policy explicit.

Semantic result: process outcome, exit status when known, and optional bounded stdout/stderr. A process exit code is not a universal semantic result for other Action types.

Failure cases: executable missing, permission denied, dispatch rejected, process non-zero exit, timeout, lost result channel, backend unavailable.

Cancellation: depends on backend support and must be tested. A cancellation request without confirmed stop may yield Unknown.

Security: prefer executable plus structured arguments over shell-string concatenation. Shell semantics must be explicit when genuinely required. Never concatenate untrusted input into a shell command.

## 15. Test adapter and evidence strategy

The Action layer must be testable without a real Termux installation:

- Unit tests: input validation, context requirements, state transitions, result/error mapping.
- Contract tests: fake adapter exercises accepted, rejected, failed, cancelled and unknown outcomes.
- Integration tests: real adapter against the device's Termux installation.
- End-to-end: UI intent through Action to adapter and back to UI.

The fake adapter validates the contract only; it does not prove Termux behavior. Real-device evidence remains required for G2 integration criteria.

## 16. G2 acceptance mapping

| G2 criterion | Design mechanism | Evidence still required |
|---|---|---|
| UI never directly executes transport | UI → use case/Action → execution interface → Adapter | dependency/code audit |
| Action identity explicit | actionType + version + executionId | unit and device trace |
| Inputs validated | typed input + layered validation | valid/invalid test cases |
| Result structured | ActionResult semantic schema | success/failure/unknown tests |
| Error distinguishable | ActionError category and source | validation vs runtime failure tests |
| Cancellation semantics known | explicit request vs confirmed stop | per-Action device tests |
| Unknown representable | explicit Unknown terminal outcome | lost callback/process/channel test |

## 17. Open decisions — intentionally not settled

- Final namespace and versioning policy for Action IDs.
- Final Kotlin interfaces, sealed types and serialization.
- Exact Context schemas and ownership for Project/Workspace/Location/Environment.
- Capability declaration/availability API.
- Placement of risk and permission metadata (Action, Capability or both).
- Whether Intent Resolution is a separate service.
- Action registry or dynamic discovery.
- Queue/concurrency policy and composite Action orchestration.
- Persistence/reconciliation of execution state and Unknown outcomes.
- Event stream implementation.
- Exact retry, timeout and cancellation mechanisms per adapter.
- Final Termux transport and filesystem mechanism.
- Whether CreateDirectory and WriteFile use Android APIs, SAF, Termux-side operations, or different adapters.

These decisions remain open until the relevant architecture documents and prototypes provide evidence.

## 18. Proposed next work (before implementation)

1. Review this candidate contract against canonical `02_Capability_Model.md` and `05_Project_Workspace.md` to resolve capability/context vocabulary without inventing their schemas.
2. Agree on the exact minimal vertical slice and test cases for the three Actions.
3. Draw the dependency boundary and data flow for the prototype, including fake and real adapters.
4. Only then define the smallest Kotlin interfaces needed to run the tests.
5. Implement in `Atlas-Prototype` only; do not modify canonical architecture docs as a side effect.

## 19. Source alignment and limits

This draft is derived from the canonical Action Architecture's distinctions between Intent, Action, Capability, Command and Feature; its candidate Action Contract; lifecycle, semantic Result, Error, Progress, Events, Cancellation, Recovery, Risk, Execution Boundary, testing model and open questions.

The G2 state list and pass criteria come from canonical `09_Validation_Gates.md`. Sprint deliverables and exit criteria come from canonical `11_Roadmap_Sprints.md`.

Where the canonical sources mark a point as candidate, proposal, open or deferred, this draft preserves that status. The concrete field names and three Action input sketches here are **prototype design proposals**, not canonical decisions.


## 20. Canonical cross-check amendments (required invariants)

The following clarifications come from the review recorded in `g2-canonical-crosscheck.md`. They constrain this candidate design but do not finalize canonical schemas.

### 20.1 Distinct identities and locations

The following are never interchangeable:

```text
ProjectId ≠ RootReference ≠ CurrentLocation ≠ TerminalCWD
```

- `projectRef` identifies a Project, never a filesystem root.
- `rootReference` is a typed reference to a root location; it is not the Project identity.
- `currentLocation` is the location relevant to the current operation/navigation context.
- `terminalCwd` is the working directory of a particular terminal/process session.
- A change to one does not silently mutate the others.

### 20.2 Typed location references

Do not represent every location as an unqualified String path. A candidate Location reference must preserve its kind and provenance. Candidate representations may include a Termux filesystem path, Android filesystem path, or SAF DocumentUri. These are examples, not a finalized type system; a Path and a URI are not interchangeable.

A location reference may identify a Project Root, subdirectory, file, repository root or terminal working directory. The semantic role must be explicit.

### 20.3 Context resolution and provenance

- Context references are optional unless required by the specific Action.
- A filesystem Action is not automatically Project-scoped.
- `workspaceRef` groups context; it does not own resources and does not grant filesystem access.
- Every resolved context value must make its source observable: explicit user input or resolution from active context.
- If a required value is missing, stale, inaccessible or ambiguous, validation stops before dispatch and returns a structured outcome. The system must ask the user when ambiguity cannot be resolved safely.
- Context is not a place to store secrets.

### 20.4 Capability and interaction distinctions

- Declaring a required Capability does not establish that it is currently available. Availability must be checked at validation/dispatch time.
- Interaction Tier (Native Visual, Guided, Direct Terminal) is a presentation/interaction choice, not an Action identity or Capability.
- Process execution and interactive Terminal/PTY remain distinct capabilities and execution modes.

### 20.5 Schema and backend restraint

G2 does not finalize Context, Project, Workspace, Location, RootReference or Environment schemas. It also does not select a universal backend for CreateDirectory or WriteFile. Backend choice must follow the semantic location kind, required guarantees and device evidence.
