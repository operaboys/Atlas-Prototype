# G2 — Execution / Action Reality Test Card

Status: **PLANNED — not yet implemented or validated**  
Source of gate and acceptance criteria: canonical `Project-Atlas/canonical/09_Validation_Gates.md`, section 7, and `canonical/11_Roadmap_Sprints.md`, Sprint 2.

## 1. Purpose

Validate that Atlas can represent and execute user intent through an explicit Action abstraction, without the UI directly issuing Termux transport calls or becoming command-centric.

The prototype must exercise the real path:

```text
UI
 ↓
Intent
 ↓
Action
 ↓
Validation
 ↓
Execution
 ↓
Adapter
 ↓
Termux
 ↓
Result
 ↓
UI
```

## 2. Hypothesis

A user-facing intent can be represented as a typed Action with explicit identity and execution context, validated before dispatch, executed through an adapter, and returned as a structured result. The UI should consume the result contract rather than Termux-specific Intent extras or raw transport details.

## 3. Candidate actions

The canonical gate suggests at least these three real Actions:

- `CreateDirectory`
- `WriteFile`
- `RunCommand`

Each must be an Action with explicit inputs and outcomes. The first two are filesystem operations; the third exercises the existing Termux integration. Do not assume all three must use the same low-level transport.

## 4. Required concepts to exercise

- Action identity is explicit and stable for one requested operation.
- ExecutionContext carries the context needed to validate and execute the action.
- ActionResult is structured and independent of UI presentation.
- Validation occurs before execution.
- Adapter boundary isolates the selected execution mechanism.
- Failure is represented explicitly.
- Cancellation semantics are documented.
- An unknown outcome can be represented without misreporting it as success or failure.

## 5. Acceptance criteria

```text
[ ] UI does not execute transport directly
[ ] Action identity is explicit
[ ] Result is structured
[ ] Failure is explicit
[ ] Cancellation semantics are known
[ ] Unknown outcome is representable
```

These are the Sprint 2 exit criteria from the canonical roadmap. A successful build alone is not a pass.

## 6. Test design — to be detailed before implementation

For each candidate Action, define:

- stable Action type and unique execution identity
- required inputs and input validation
- ExecutionContext fields and ownership
- adapter contract and transport boundary
- success result schema
- validation failure and execution failure schemas
- cancellation behavior and race conditions
- timeout / lost callback / process restart behavior
- unknown-outcome handling and recovery
- observable logs and reproducible device steps

The design must explicitly decide whether `CreateDirectory` and `WriteFile` are Atlas-owned filesystem operations, Termux-executed operations, or separate adapter-backed capabilities. Do not infer this from the Experiment 5 result-file implementation.

## 7. Non-goals and constraints

- This card does not authorize implementation of the full Atlas architecture.
- Do not turn the prototype UI into the final UI.
- Do not treat `RUN_COMMAND` as the Action abstraction; it is one possible execution adapter.
- Do not settle terminal/PTY architecture in G2.
- Do not assume callback or shared-storage result files are the final result transport.
- Keep prototype experiments in `Atlas-Prototype`; do not copy implementation into canonical `Project-Atlas` without a separate decision.

## 8. Evidence and decision record

Evidence from Experiment 5 is recorded in `docs/experiment-05-result-recovery.md`. It validates a result-recovery mechanism under observed conditions, but does not validate the Action abstraction.

G2 remains **PLANNED** until the test design is reviewed, implemented in the prototype, and its acceptance criteria are supported by device evidence.
