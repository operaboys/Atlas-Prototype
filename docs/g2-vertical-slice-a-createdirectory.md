# G2 Vertical Slice A — CreateDirectory

Status: **SCOPE PROPOSAL — ready for review; not implemented**
Repository: `operaboys/Atlas-Prototype`, branch `main`.
Related:
- `g2-action-contract-design.md`
- `g2-action-test-scenarios.md`
- `g2-canonical-crosscheck.md`
- Canonical `Project-Atlas/canonical/03_Action_Architecture.md`
- Canonical `Project-Atlas/canonical/09_Validation_Gates.md`
- Canonical `Project-Atlas/canonical/11_Roadmap_Sprints.md`

## 1. Goal

Prove one complete semantic Action path, without allowing UI to issue a transport operation:

```text
UI
 ↓ user intent
CreateDirectory request
 ↓
Action identity + explicit input + ExecutionContext
 ↓
Validation
 ↓
Execution interface
 ↓
Fake adapter (first)
 ↓
Structured ActionResult
 ↓
UI presentation
```

After the contract path is proven with a fake adapter, add one real filesystem adapter selected through a separate evidence-based comparison and verify the created directory independently.

## 2. Why CreateDirectory first

- It is a bounded filesystem operation with an independently observable postcondition.
- It can exercise explicit location context, conflict policy, validation, adapter isolation and structured result without introducing interactive process/PTY behavior.
- It is less ambiguous than WriteFile, which adds content sourcing, overwrite, partial-write and atomicity questions.
- It avoids treating a shell command as the Action abstraction.

This choice is a prototype sequencing decision, not a canonical priority decision for all Atlas features.

## 3. In-scope behavior

One user-triggered operation:

**Create a single child directory under an explicitly selected, authorized parent location.**

Required request data:
- `actionType`: candidate stable semantic ID `atlas.files.create-directory`.
- `actionVersion`: candidate contract version `1`.
- `executionId`: unique per invocation.
- `parentLocation`: typed location reference; explicit selection for this slice.
- `directoryName`: one child name, not an arbitrary shell command or unvalidated path.
- `conflictPolicy`: `CREATE_ONLY` for the first slice.

Required context:
- execution environment / adapter context only where required by the selected adapter;
- context provenance recorded as explicit selection;
- no implicit Project or Workspace requirement.

The selected parent location must not be inferred from Project Root, Current Location or Terminal CWD. No Project is required for this slice.

## 4. Explicitly out of scope

- Project creation, Project identity or Workspace integration.
- Implicit active-context resolution.
- Recursive directory creation.
- Arbitrary nested paths in `directoryName`.
- Rename, delete, move, copy or WriteFile.
- RunCommand, shell command construction, Terminal or PTY.
- Multi-step/composite Actions.
- Background queue, concurrency policy beyond duplicate-target conflict protection.
- General-purpose filesystem abstraction or final Location/RootReference schema.
- Final persistence, event bus, retry framework or cancellation framework.
- Production UI styling.

## 5. Input and validation rules

The first slice must validate independently of Compose/UI:

1. Parent location reference is present, typed and explicitly selected.
2. Reference resolves to an existing directory.
3. Reference is accessible and writable using the chosen adapter's actual permission model.
4. Directory name is exactly one child name:
   - non-empty after validation;
   - not `.` or `..`;
   - contains no path separators;
   - contains no NUL/control characters;
   - conforms to the selected backend's supported name constraints.
5. Conflict policy is explicitly `CREATE_ONLY`.
6. Target does not already exist at validation time; adapter must still handle a race where it appears before creation.
7. Required Filesystem capability is declared and its current availability is checked at execution time.

Validation rejection must return a structured result and must not call the adapter. Runtime permission or conflict races must be reported by the adapter as execution outcomes, not hidden as validation success.

## 6. Adapter strategy — deliberately staged

### Stage A: Fake adapter

Implement and test the Action contract against a deterministic fake:
- success;
- invalid input (must not dispatch);
- parent missing/inaccessible;
- target conflict;
- adapter rejection before side effect;
- runtime failure;
- accepted operation with lost result / Unknown.

The fake records invocation count and request fields so tests can prove that invalid requests never reach the adapter.

### Stage B: real backend decision

Do not select the real backend in advance. Compare only mechanisms that can honor the explicit typed location and its permissions:
- Android/SAF document operations;
- direct filesystem API where platform access genuinely permits it;
- Termux-side operation only if there is a concrete requirement that the other mechanisms cannot satisfy.

The existing Experiment 5 SAF result directory proves only that the prototype can create/read its dedicated result directories through its current SAF flow. It does not prove a universal filesystem adapter or authorize reuse of that mechanism for arbitrary user locations.

Record for each candidate:
- supported location kinds;
- permission and grant lifetime;
- path/URI mapping requirements;
- race/conflict semantics;
- result and postcondition verification;
- failure modes;
- security boundary;
- device/API-level constraints.

Choose one backend for the explicitly supported location kind in this test. Do not generalize beyond evidence.

### Stage C: real-device integration

Run the same semantic Action through the real adapter on the phone:
- choose a disposable test parent via an explicit platform picker;
- create a uniquely named child directory;
- independently inspect the parent through the provider / file manager;
- verify the exact target exists and is a directory;
- attempt the same name again and verify Conflict without modifying the existing directory;
- revoke or remove access where feasible and verify PermissionDenied / unavailable behavior;
- preserve executionId and structured result in logs, without logging private content.

## 7. Candidate result contract for this slice

Success:

```text
ActionResult
  executionId
  actionType
  actionVersion
  status = Success
  data:
    createdLocation: typed Location reference
  summary
  warnings[]
  startedAt?
  completedAt?
```

Conflict / validation / runtime failure:

```text
ActionResult
  executionId
  actionType
  actionVersion
  status = Failure
  error:
    category = Conflict | InvalidInput | PermissionDenied
              | CapabilityUnavailable | FilesystemFailure
    source = Validation | Adapter | Runtime
    userMessage
    technicalDetails? (bounded/redacted)
```

Unknown:

```text
ActionResult
  executionId
  actionType
  actionVersion
  status = Unknown
  summary
  diagnostics? (bounded/redacted)
```

These are conceptual shapes for this slice, not final serialization or Kotlin types. If an adapter can prove no dispatch occurred, preserve that fact in metadata/diagnostics; do not mislabel it as an executed failure.

## 8. Lifecycle and cancellation

Minimum lifecycle to demonstrate:
`Idle → Validating → Running → Success | Failure | Unknown`.

- Do not enter Running before validation passes and adapter accepts the request.
- For this short filesystem operation, cancellation is **not promised** in the first slice.
- If the selected backend exposes no reliable cancellation, declare cancellation unsupported for this Action implementation.
- Do not add a Cancel button that only changes UI state.
- Unknown must be representable in the Action contract and fake-adapter tests, even if the first real adapter rarely produces it.

The canonical G2 gate asks for known cancellation semantics. “Unsupported, explicitly documented” is a valid finding; pretending cancellation exists is not.

## 9. UI requirements

One minimal screen/control is sufficient:
- explicit parent-location selection;
- directory-name input;
- Create button;
- visible validation state;
- semantic result summary;
- optional technical details for diagnostics.

UI responsibilities stop at collecting explicit input and presenting Action state/result. UI must not:
- create a directory directly;
- construct a Termux Intent;
- build or concatenate a shell command;
- decide success by parsing stdout;
- invent Project/Workspace context.

## 10. Test and evidence sequence

| Order | Test | Required evidence |
|---|---|---|
| 1 | Domain input validation | Unit tests for valid and invalid names/references |
| 2 | No dispatch on validation failure | Fake adapter invocation count remains zero |
| 3 | Fake success | Structured Success and typed created-location data |
| 4 | Fake conflict/failure | Correct semantic error category/source |
| 5 | Fake Unknown | Unknown survives through presentation; no false Failure |
| 6 | UI boundary audit | No platform/Termux transport call in UI layer |
| 7 | Real backend comparison | Written evidence for selected location kind |
| 8 | Real create | Independent postcondition: target exists as directory |
| 9 | Real conflict | Second create returns Conflict; original remains unchanged |
| 10 | Permission loss | No false Success; structured unavailable/permission outcome |
| 11 | Correlation/logging | All events/results correlate by executionId; sensitive data redacted |

G2 is not passed by this slice alone. It is the first vertical slice; WriteFile and RunCommand plus the remaining G2 criteria still need their own evidence.

## 11. Definition of Done for Vertical Slice A

- [ ] Action identity, version and executionId are explicit.
- [ ] Parent Location is typed and explicitly selected.
- [ ] No Project/Workspace/TerminalCWD assumptions are introduced.
- [ ] Validation is independent of UI.
- [ ] Invalid request never reaches adapter.
- [ ] Fake adapter tests success, conflict, failure and Unknown.
- [ ] UI has no direct transport/backend dependency.
- [ ] Real backend selected only after documented comparison.
- [ ] Real device creates a directory at the requested location.
- [ ] Postcondition is independently verified.
- [ ] Conflict and permission failure are observed and structured.
- [ ] Cancellation limitation is explicit and truthful.
- [ ] Evidence and unresolved decisions are recorded.

## 12. Decision requested before implementation

Review and approve this scope, especially:
1. explicit parent location only (no implicit Project/Workspace context);
2. one child directory name and `CREATE_ONLY` policy;
3. fake adapter first;
4. real backend selected only after location/permission evidence;
5. no cancellation UI until actual cancellation semantics exist.

Once this scope is approved, the next engineering artifact should be a dependency/data-flow diagram and a small interface proposal, followed by tests. Do not begin broad implementation or change canonical architecture documents as part of this prototype slice.
