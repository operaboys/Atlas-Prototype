# G2 Vertical Slice A — Dependency & Data-Flow Diagram

Status: **DESIGN PROPOSAL — not implemented**
Scope: `CreateDirectory` only.
Companion: `g2-vertical-slice-a-interfaces.md`.

## 1. Dependency direction

```mermaid
flowchart TB
    UI[Compose UI] --> VM[CreateDirectory Presenter]
    VM --> UC[CreateDirectory Use Case]
    UC --> VAL[CreateDirectory Validator]
    UC --> PORT[DirectoryCreationPort]
    PORT -. implemented by .-> FAKE[Fake Directory Adapter]
    PORT -. later implemented by .-> REAL[One selected real adapter]
    FAKE --> RES[ActionResult]
    REAL --> RES
    RES --> UC
    UC --> VM
    VM --> UI
    subgraph Domain
      UC
      VAL
      PORT
      RES
    end
    subgraph Presentation
      UI
      VM
    end
    subgraph Infrastructure
      FAKE
      REAL
    end
```

Dependency rule: source dependencies point inward. Domain contracts do not import Compose, Android framework, SAF, Termux, `Intent`, `PendingIntent`, `Uri`, or filesystem implementation classes.

## 2. Runtime data flow

```mermaid
sequenceDiagram
    actor User
    participant UI as Compose UI
    participant P as Presenter
    participant U as CreateDirectory Use Case
    participant V as Validator
    participant A as DirectoryCreationPort
    participant B as Adapter
    User->>UI: Select parent + enter one child name
    UI->>P: Submit user input
    P->>U: CreateDirectory request
    U->>V: Validate typed input/context
    alt Invalid input or unresolved parent
        V-->>U: Validation errors
        U-->>P: Failure (source=Validation), no dispatch
        P-->>UI: Render semantic failure
    else Valid request
        V-->>U: Validated request
        U->>A: create(validated request)
        A->>B: Adapter implementation
        alt Adapter creates directory
            B-->>A: Created location evidence
            A-->>U: Success result
        else Conflict / permission / I/O error
            B-->>A: Typed adapter outcome
            A-->>U: Failure result
        else Outcome cannot be established
            B-->>A: Uncertain outcome
            A-->>U: Unknown result
        end
        U-->>P: ActionResult
        P-->>UI: Render semantic result
    end
```

## 3. Ownership boundaries

| Element | Owns | Must not own |
|---|---|---|
| Compose UI | User input and rendering | Validation truth, filesystem calls, transport |
| Presenter/ViewModel | Presentation state and invocation | Backend selection or shell syntax |
| Use Case | Action identity, executionId, orchestration, result semantics | Android/Termux APIs |
| Validator | Name and request rules; context/capability checks through supplied abstractions | Performing the directory creation |
| DirectoryCreationPort | Domain-facing operation contract | Concrete Android/SAF/Termux implementation |
| Adapter | Mapping typed location to chosen mechanism; translating errors | UI state or Action identity |
| Fake adapter | Deterministic test outcomes and invocation evidence | Claims about real-device behavior |

## 4. Key invariants

- Invalid requests never call the port.
- Only an accepted adapter call may move lifecycle to Running.
- A pre-dispatch rejection is distinguishable from a runtime failure.
- Success requires a created-location reference/evidence, not merely a successful method return with no postcondition.
- A conflict race is checked again by the adapter at creation time.
- Unknown is preserved if dispatch may have happened but the outcome cannot be established.
- UI never imports infrastructure implementation packages.
- The real adapter is not selected by this diagram; it remains a later evidence-based decision.

## 5. Proposed package dependency sketch

```text
org.atlas.prototype
├── presentation.createdirectory
│   ├── CreateDirectoryScreen
│   └── CreateDirectoryViewModel
├── domain.action
│   ├── ActionResult
│   ├── ActionError
│   └── ActionStatus
├── domain.files
│   ├── CreateDirectory
│   ├── CreateDirectoryRequest
│   ├── DirectoryCreationPort
│   └── CreateDirectoryValidator
└── infrastructure.files
    ├── FakeDirectoryCreationAdapter
    └── (later) selected real adapter
```

This is a proposed organization, not a requirement to create all packages/files now. The existing Experiment 5 classes remain separate until a deliberate refactor is approved.
