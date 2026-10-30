# G2 Action Contract — Canonical Cross-check

Status: **PASS WITH CLARIFICATIONS — design only**
Reviewed: 2026-10-30
Workspace: `operaboys/Atlas-Prototype`, branch `main`.

## Sources reviewed

- `Project-Atlas/canonical/02_Capability_Model.md` (v1.0-draft; Architecture Draft / Decision Candidate)
- `Project-Atlas/canonical/05_Project_Workspace.md` (v1.0-draft; Architecture Draft / Decision Candidate)
- `Project-Atlas/canonical/03_Action_Architecture.md` (Architecture Draft / Decision Candidate)
- `Project-Atlas/canonical/09_Validation_Gates.md` (v1.0; Validation Contract / Pre-Implementation Gate)

This is a source-alignment review, not a change to canonical architecture.

## 1. Verdict

The current `g2-action-contract-design.md` is directionally aligned. No blocking contradiction was found in its main boundaries:

- Intent is the user's goal; Action is the semantic operation.
- Capability is system ability; Command is an implementation detail.
- UI must not own transport execution.
- Project identity is not its filesystem path.
- Workspace is active context/grouping, not a directory, screen or Project.
- Unknown outcome must not be reported as Success or Failure without evidence.

The contract remains a **candidate design**. It is not a final API, and this review does not mean G2 has passed.

## 2. Capability Model alignment

Aligned:
- Action, Capability, Command and Feature are kept distinct.
- Filesystem and Process are separate Core Candidates.
- Process is not conflated with the first-class interactive Terminal capability.
- Capability semantics do not force a particular implementation.
- Capability existence is distinct from current availability.
- Safety should hide syntax, never consequences.

Clarifications:
- Context is a Core Architectural Candidate in 02, but its model/API is not final.
- A declared required Capability does not prove current availability; validation must check it.
- Risk examples in 02 remain proposals, not a final security contract.
- Interaction Tiers (Native Visual, Guided, Direct Terminal) are presentation choices, not Action or Capability types.

## 3. Project & Workspace alignment

Aligned:
- ProjectId is independent of RootPath.
- Root may be Missing, Inaccessible, Moved or Unknown without deleting Project identity.
- Workspace groups Project(s), locations, sessions and related state; it does not own filesystem resources.
- Active Project, Project Root, Current Location and Terminal CWD are distinct.
- Explicit context is allowed; implicit context must be traceable.
- Ambiguous context must be clarified, not guessed.
- Path and URI are different representations.
- Live runtime objects (Activity, process, PTY, socket) are not durable persisted state.

Required clarifications for the candidate contract:
1. Use a typed semantic Location reference, not a generic string path. It may refer to Project Root, subdirectory, file, repository root or terminal working directory; these are not interchangeable.
2. Preserve the invariant: `ProjectId ≠ RootReference ≠ CurrentLocation ≠ TerminalCWD`.
3. `projectRef` is optional unless the specific Action requires Project context. Do not make every filesystem Action implicitly Project-scoped.
4. `workspaceRef` is contextual grouping; it neither owns files nor grants filesystem access.
5. Context provenance must be observable: explicit input versus resolution from active context.
6. Missing, stale, inaccessible or ambiguous required context blocks dispatch and returns a structured outcome.
7. Keep RootReference typed; candidate kinds include TermuxPath, AndroidPath and DocumentUri. Do not finalize its schema in G2.

## 4. G2 gate alignment

The draft matches the canonical vertical slice:
`UI → Intent → Action → Validation → Execution → Adapter → Termux → Result → UI`.

It also matches the G2 states:
`Idle, Validating, Running, Success, Failure, Cancelled, Unknown`.

And the canonical pass criteria:
- UI never directly executes transport.
- Action identity is explicit.
- Inputs are validated.
- Result is structured.
- Error is distinguishable.
- Cancellation semantics are known.
- Unknown outcome is representable.

A schema draft does not pass G2. Device evidence and dependency/code audit are still required. Canonical Action lifecycle, Result/Error, events, cancellation and recovery details remain proposed/open/deferred where the source says so.

## 5. Three candidate Actions

| Action | Alignment | Caution |
|---|---|---|
| CreateDirectory | Filesystem is a Core Candidate | Destination may be TermuxPath, AndroidPath or DocumentUri; don't assume one backend or Project root |
| WriteFile | Filesystem includes write responsibility | Conflict policy must be explicit; partial write and atomicity depend on backend |
| RunCommand | Process is a Core Candidate; Command is not the Action abstraction | Keep one-shot process separate from interactive Terminal/PTY; don't claim cancellation unless confirmed |

These are suitable G2 candidates, but their schemas and backend mappings are not finalized.

## 6. Invariants to carry into the candidate contract

- ProjectId, RootReference, CurrentLocation and TerminalCWD are distinct.
- Location is typed; Path and URI are not interchangeable.
- Context references are optional and Action-specific.
- Context provenance is observable.
- Ambiguous, stale, missing or inaccessible required context blocks dispatch.
- Workspace groups context; it does not own resources or grant access.
- Capability declaration and current availability are distinct.
- Interaction Tier is not Action or Capability identity.
- G2 does not define final Context, Project, Workspace or RootReference schemas.
- Do not select a CreateDirectory/WriteFile backend before filesystem evidence.

## 7. Still open

- Context schema and provenance model.
- Capability availability API.
- Location/reference type system.
- Project/Workspace reference integration.
- Filesystem backend selection.
- Risk/permission metadata ownership.
- Lifecycle persistence, events, retries, cancellation and timeout implementation.
- Kotlin interfaces, serialization and package structure.

## 8. Review decision

**PASS WITH CLARIFICATIONS** for continuing design work only.

The candidate contract is not contradicted by the reviewed canonical documents, provided the clarifications above are incorporated. This is not G2 approval and does not authorize skipping test design.

Next: amend the candidate contract with these invariants, then define measurable G2 test scenarios and evidence for each Action before writing Kotlin interfaces.
