# G2 Decision Record — CreateDirectory Resource Scope

- Decision ID: G2-ADR-001
- Status: Approved direction for prototype validation; not a final canonical architecture lock
- Date: 2026-10-31
- Scope: CreateDirectory resource scope and first real-adapter validation target
- Supersedes: No canonical decision. This resolves the open question in the Prototype comparison only.

## 1. Decision

Atlas Filesystem must be designed to address multiple resource domains through distinct, type-aware references and adapters. It must not collapse Termux paths, Android document URIs, Android app-specific paths, and shared-storage paths into one interchangeable string path.

For the current G2 Action Reality work:
1. Keep one semantic `CreateDirectory` Action with `CREATE_ONLY` behavior.
2. Validate the first real execution path against a disposable directory inside the Termux private filesystem.
3. Treat Termux RUN_COMMAND as the current candidate execution mechanism for this first noninteractive filesystem operation, behind the adapter boundary.
4. Keep SAF as a separate future/parallel resource adapter for user-selected Android document trees. Do not treat a SAF content URI as a Termux path.
5. Keep Atlas app-specific storage as an Atlas-owned storage domain for app-private data, metadata, caches, staging, and logs—not as the default Project root.
6. Do not implement all adapters in this G2 slice. G2 validates the Action contract and one real execution path; broader resource coverage belongs to subsequent Project/Filesystem validation.

## 2. Why this is the selected direction

### Product identity and critical path

Atlas is a native Android graphical shell/UX layer for the Termux/Linux ecosystem. Its core promise is to expose Linux/Termux capabilities through a visual interface without replacing Termux or hiding the terminal escape hatch.

The canonical roadmap orders:
- G1: Termux Reality
- G2: Execution / Action Reality
- G3: Project / Filesystem Reality
- G4: Terminal Reality
- later lifecycle/recovery and implementation-readiness gates.

The first real CreateDirectory validation should therefore exercise the Termux-backed path that the Project model is expected to reference, while avoiding premature claims that all Project roots or all Android resources are solved.

### Canonical filesystem boundary

The Termux integration specification explicitly separates:
- Termux private filesystem;
- Android shared/external storage;
- user-selected document/tree access;
- Atlas private storage.

It also maps:
- Termux project root → Termux-side mechanism candidate;
- Android user document → Android URI/SAF candidate;
- cross-app file handoff → URI/FileProvider candidate;
- Atlas private file → Android-native storage candidate.

It explicitly says none of these mechanisms should be treated as universal.

### Project identity and root semantics

Project identity is not its directory path. A Project has a stable identity and a Root Reference that may become missing, inaccessible, moved, or unknown. Project and Workspace are not directories, and Workspace does not own filesystem resources.

Therefore the resource reference must preserve its kind and resolution authority. A root changing or becoming unavailable must not silently change Project identity or cause Atlas to invent a replacement path.

### Action abstraction

CreateDirectory remains a semantic Action. It must not expose RUN_COMMAND, shell syntax, Android URI APIs, or platform path types in its domain contract.

The Action receives an explicit parent resource reference. The adapter resolves that reference within its own resource domain and reports semantic outcomes. UI navigation state must not silently supply an ambiguous parent.

## 3. Why not choose SAF as the first real adapter?

SAF is the correct Android-side mechanism for user-selected document trees and provider-backed documents. It provides scoped URI access and is not equivalent to a POSIX path.

But:
- a content URI is not inherently addressable from a Termux process as a normal filesystem path;
- the current prototype's SAF work demonstrates selecting a result folder and recovering Termux result files through that folder; it does not prove a generic SAF Filesystem adapter or a bridge into Termux private storage;
- choosing SAF first would validate user-selected Android document operations, not the primary Termux-backed Project-root execution path.

SAF remains a valid distinct adapter candidate and must be validated before claiming support for user-selected document trees.

## 4. Why not choose Atlas app-specific storage as the Project root?

App-specific storage is appropriate for Atlas-owned data. It is isolated from Termux by Android's app sandbox and does not automatically provide a normal path usable by Termux tools.

Choosing it as the Project root would prove that Atlas can create a directory in its own sandbox, not that Atlas can create or manage a Termux/Linux project workspace.

It is therefore not the default Project root for this product direction. It remains a valid storage domain for Atlas-private resources.

## 5. Why Termux RUN_COMMAND first?

It is the documented public integration boundary for noninteractive Termux command execution. The user's current Termux setup has already demonstrated:
- RUN_COMMAND permission checks;
- service availability checks;
- foreground and background execution;
- result callback and result-file paths;
- structured stdout/stderr/exit code and Termux internal error handling;
- the fact that command execution and callback delivery can diverge.

This is sufficient evidence to justify a focused CreateDirectory spike, but not enough to declare the Filesystem adapter validated.

Outstanding risks:
- Termux availability, version and external-app policy;
- RUN_COMMAND permission and package visibility;
- safe argument passing and path validation;
- Termux-side access to the selected parent;
- CREATE_ONLY race semantics;
- verification from the authoritative Termux filesystem;
- process/lifecycle interruption and UNKNOWN result handling;
- shared-storage permission differences;
- result privacy and secret-safe diagnostics.

RUN_COMMAND must remain a transport mechanism inside the Termux adapter, not a Capability or Action identity.

## 6. Scope boundaries

### In scope now
- A disposable parent under Termux private home.
- A single child directory name.
- CREATE_ONLY.
- Explicit parent reference.
- Safe, non-shell-interpolated invocation.
- Semantic error mapping.
- Postcondition verification from Termux's filesystem context.
- Unknown outcome when completion cannot be established.
- Tests for conflict, permission/service unavailable, invalid input, inaccessible parent, and interrupted result delivery.

### Explicitly out of scope for this G2 validation
- Arbitrary Android shared-storage browsing.
- Generic SAF provider support.
- Converting SAF URIs to Termux paths.
- Atlas app-private storage as a Project root.
- Multi-root Project implementation.
- Automatic path inference from current UI/terminal directory.
- Silent changes to Termux security configuration.
- Implementing all Filesystem operations (copy/move/delete/etc.).

## 7. Required resource-reference model direction

The existing opaque reference direction is retained, with a stricter invariant:

A resource reference must identify:
- resource kind/domain;
- opaque locator or provider identity;
- authority/resolver that can resolve it;
- access/permission context as needed;
- provenance of explicit selection or deliberate resolution.

Domain must not parse or normalize platform locators. Resolution belongs to the matching adapter or a dedicated infrastructure resolver.

The current `LocationKind` enum and `ParentLocationRef` are prototype-level placeholders. They are not yet approved as the final canonical RootReference schema. In particular, do not add path-string fallback behavior that guesses a resource domain.

## 8. G2 real-adapter acceptance criteria

The Termux-backed CreateDirectory adapter may be considered validated only when all of the following are evidenced on the target device:

1. Termux is installed and the required documented service is available.
2. Permission, package visibility and external-app policy are checked without silently modifying security settings.
3. Parent reference resolves to the exact disposable Termux directory selected for the test.
4. Invalid names and invalid/out-of-scope parent references are rejected before dispatch.
5. A new child is created exactly once.
6. An existing child produces Conflict and is never overwritten or reused as a successful create.
7. The operation is race-safe to the extent guaranteed by the underlying primitive; the implementation must document any residual race.
8. Success is returned only after Termux-side verification confirms the child is a directory under the intended parent.
9. Inaccessible parent, permission denial, unavailable service and execution failure map to distinct semantic outcomes.
10. If dispatch may have happened but verification/result is lost, the Action returns UNKNOWN rather than guessing Failure or Success.
11. Logs do not expose secrets or unrelated command output.
12. The test is reproducible and records device, Android/API, Termux version/configuration, exact test parent, permissions, steps, observations and evidence.

Passing this G2 test does not pass G3 Project/Filesystem Reality. G3 must still validate Project identity, root reference persistence, missing/inaccessible/moved root states, and the relationship between Project and Filesystem.

## 9. Deferred SAF validation

A separate SAF test card is required before Atlas claims support for user-selected document trees:
- select a disposable tree with the system picker;
- persist and revalidate the URI grant;
- create a child through DocumentsContract/provider APIs;
- query and reopen the created document;
- test duplicate names, revoked grants, unavailable provider, unsupported create behavior and null/ambiguous provider responses;
- verify that no code path treats the URI as a Termux POSIX path;
- record provider-specific behavior.

## 10. Deferred Atlas-private storage validation

A separate native-storage test is required only for Atlas-owned data:
- create/read/write within app-specific storage;
- verify after process restart;
- document uninstall/data-clear lifecycle;
- confirm no assumption that Termux can access it.

## 11. Consequences

Positive:
- The first real Action test exercises Atlas's primary Termux/Linux value proposition.
- The semantic Action remains independent from its transport.
- Resource ownership and permissions remain explicit.
- SAF and Atlas-private storage are preserved as legitimate future resource domains without distorting the first G2 slice.

Costs and limitations:
- G2 initially validates only the Termux private filesystem path.
- User-selected Android document trees remain unsupported until a distinct SAF adapter is validated.
- A multi-domain Filesystem abstraction and final RootReference schema remain open for G3.
- RUN_COMMAND lifecycle and UNKNOWN semantics require deliberate testing.

## 12. Revisit conditions

Reopen this decision if:
- canonical product scope changes to prioritize Android shared documents over Termux workspaces;
- the Termux-backed Project-root test fails a P0 requirement;
- Termux RUN_COMMAND cannot provide safe and verifiable CREATE_ONLY semantics;
- Android platform constraints invalidate the assumed path;
- a validated, documented alternative provides a materially better fit without violating the adapter boundary.

## 13. Source basis

Canonical Atlas documents:
- `canonical/02_Capability_Model.md`
- `canonical/03_Action_Architecture.md`
- `canonical/04_Termux_Integration.md`
- `canonical/05_Project_Workspace.md`
- `canonical/09_Validation_Gates.md`
- `canonical/11_Roadmap_Sprints.md`

Prototype evidence:
- G2 CreateDirectory contract and tests;
- Experiment 5 Termux RUN_COMMAND and SAF result-file recovery;
- `docs/g2-createdirectory-adapter-comparison.md`;
- `docs/g2-stage-a-boundary-audit.md`.

External technical references:
- Termux RUN_COMMAND Intent: https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent
- Android Storage Access Framework: https://developer.android.com/guide/topics/providers/document-provider
- Android app-specific storage: https://developer.android.com/training/data-storage/app-specific

End.
