# G2 — CreateDirectory Adapter Comparison

Status: Evidence-based comparison / decision support
Scope: Atlas-Prototype G2 CreateDirectory, compared against current canonical Atlas architecture.
This document does not select or implement a production adapter.

## 1. Decision context

Canonical constraints applied:
- Action expresses semantic intent; command/transport is implementation.
- Filesystem is a core capability; it must not assume direct access to Termux private storage.
- Context is explicit when ambiguity matters; UI navigation state is not authoritative context.
- Execution and adapters own the "how"; Domain owns semantic validation and result mapping.
- Execute → verify postcondition → report result where appropriate.
- Unknown is a real outcome; dispatch acceptance or missing callback is not proof of success.
- Project identity is independent from root path; Atlas references external resources and does not automatically own them.
- Validation gates require real-device evidence and reproducible success/failure, not a happy-path-only prototype.

The current G2 contract is a single semantic operation: create one child directory under an explicitly supplied parent, with CREATE_ONLY conflict behavior.

## 2. The three candidate surfaces

A. Android Storage Access Framework (SAF): use a user-granted document-tree URI and create a child document/directory through the provider.

B. Android app-specific filesystem: create a directory under Atlas-owned internal or app-specific external storage.

C. Termux RUN_COMMAND: dispatch a bounded command to Termux to create a directory at a Termux-visible path, then verify it in the Termux filesystem.

These are not interchangeable backends for the same universal path. They expose different ownership, permission, visibility, and reference semantics.

## 3. Comparison matrix

| Criterion | SAF document tree | Atlas app-specific storage | Termux RUN_COMMAND |
|---|---|---|---|
| Natural resource scope | User-selected document tree exposed by a DocumentsProvider | Atlas-private/app-specific storage | Termux/Linux filesystem namespace |
| Parent reference | Persistable content URI plus provider/document identity | Atlas-owned relative path or canonical app-private file reference | Termux path or Atlas-issued opaque reference resolvable inside Termux |
| User selection | Strong fit: system picker grants access to a selected tree | Usually not needed for Atlas-private data; picker can select only if separately designed | Must be explicit or resolved by a deliberate context mechanism; path must not be guessed |
| Termux visibility | Not inherently visible as a normal Termux path; provider URI is not a Linux path | Not visible to Termux by default because Android app sandbox isolates app data | Native fit: operation runs in Termux context |
| Permission model | URI-scoped read/write grant; persist grant where supported; provider may revoke or change availability | Atlas process can access its own app-specific area without broad storage permission; data is private to Atlas | Requires Termux RUN_COMMAND permission granted to Atlas and Termux external-app allowance; shared-storage access may require Termux storage setup/permission |
| Create-only behavior | Must inspect existing child names and use provider create semantics; provider behavior/races need validation | Can use atomic filesystem primitives where supported; must define race-safe behavior and filesystem semantics | Can implement with filesystem primitives in Termux; command construction and race-safe semantics must be tested |
| Result verification | Query/read child through the same URI/provider after create | Check resulting directory using Atlas filesystem APIs | Verify with a second Termux-side check; callback/exit code alone may not prove desired postcondition |
| Conflict detection | Provider query + create result; provider-specific edge cases | Filesystem existence/atomic create result | Filesystem operation exit/error + postcondition check |
| Failure modes | Provider unavailable, URI revoked, unsupported operation, permission denial, provider-specific failure | Storage unavailable/full, invalid path, I/O failure, app data cleared/uninstalled | Termux missing/disabled, permission denied, external-app policy disabled, process/service failure, path inaccessible, Termux killed or result delivery lost |
| Lifecycle / UNKNOWN | Provider call is local but provider can fail; verify after operation | Local synchronous call usually easiest to observe; process death still needs state policy | Asynchronous boundary and callback/result delivery make UNKNOWN more important; command may continue even if Atlas loses callback |
| Cross-device/provider variance | High: behavior depends on DocumentsProvider implementation | Lower for Atlas-owned app storage; volume availability still varies | Depends on Termux version/configuration, Android restrictions, and target path |
| Fits shared user files | Yes, within selected tree | No, not as a general user-shared location | Yes for Termux-owned workspace; shared storage only with Termux setup/permissions |
| Fits Termux project root | Not directly as a normal path | No, not by default | Yes |
| Atlas ownership semantics | Atlas holds a scoped reference, not ownership of provider data | Atlas owns the app-specific area and its lifecycle | Atlas orchestrates an external Termux-owned environment |
| Architectural role | Android document-resource adapter | Atlas internal storage adapter | Termux filesystem/process adapter |

## 4. Evidence and interpretation

### A. SAF

Evidence:
- SAF is designed for user-mediated access to documents and document trees through provider-issued URIs.
- Access is scoped to the selected resource rather than granting arbitrary filesystem path access.
- Persisted URI permission is a permission grant, not a guarantee that the provider or resource will remain available forever.
- A content URI is not interchangeable with a POSIX path. A Termux process cannot be assumed to consume it as a normal path.

Interpretation:
- SAF is a credible adapter for user-selected shared/document trees.
- It is not a universal bridge into Termux's private home directory.
- The adapter must keep URI/provider semantics inside infrastructure and expose an opaque domain reference.
- Provider behavior, create result, collision semantics, and post-create verification require tests against the actual provider(s) Atlas intends to support.

### B. App-specific storage

Evidence:
- Android app-specific internal storage is private to the app; other apps generally cannot access it under the Android sandbox.
- App-specific external storage is still app-scoped and is not a general shared user workspace.
- Android may remove app-specific files when the app is uninstalled.

Interpretation:
- This is appropriate for Atlas-owned metadata, caches, logs, staging data, and internal resources.
- It is not an appropriate default for a Project root expected to be used by Termux/Linux tools.
- Choosing this route for CreateDirectory would validate only "Atlas can create a directory in Atlas storage", not "Atlas can create a directory in the user's Termux workspace".
- This route can remain a separate adapter for Atlas-private resources, not the sole Filesystem adapter.

### C. Termux RUN_COMMAND

Evidence:
- Termux documents third-party execution through the RUN_COMMAND Intent and RunCommandService.
- The caller must request and receive `com.termux.permission.RUN_COMMAND`; Termux must also allow external apps via its `allow-external-apps` setting.
- Termux documents background/foreground execution and result delivery using PendingIntent; result-file support is documented for Termux >= 0.115.
- Termux notes that shared-storage paths may require Termux storage permission/setup.
- Termux result data distinguishes shell exit code from Termux internal errors. Result delivery can fail or be lost independently from command execution.

Interpretation:
- This is the most direct candidate when the target is a Termux-owned project/workspace path.
- It introduces an external process/service boundary and requires robust dispatch, lifecycle, result correlation, and UNKNOWN handling.
- Do not pass arbitrary user text as a shell command. The adapter must use a fixed executable and safely separated arguments, validate/resolve the target path, and avoid shell interpolation.
- A successful service start or callback receipt is not the postcondition. Verify the directory from the same authoritative filesystem namespace.
- RUN_COMMAND is not equivalent to an interactive terminal session; it is a command-execution interface.

## 5. Candidate-specific CREATE_ONLY semantics

The domain contract says CREATE_ONLY. Each adapter must prove that behavior rather than merely check "does it exist?" and then create, which is race-prone.

Required semantic behavior:
1. Never overwrite, merge, or silently reuse an existing child.
2. Treat an existing child as Conflict.
3. If another actor creates the child between pre-check and create, still return Conflict where the underlying primitive permits reliable detection.
4. Return Created only after verifying the child exists and is a directory in the intended parent.
5. If execution may have happened but verification cannot determine the result, return Unknown, not Failure or Success.

Adapter implementation details remain open until the relevant platform test demonstrates the guarantee.

## 6. Current evidence from Atlas prototype

Already demonstrated in the prototype:
- Termux RUN_COMMAND service availability and permission prechecks.
- Background and foreground command dispatch.
- PendingIntent callback behavior under tested lifecycle conditions.
- SAF selection of Documents/AtlasResults and result-file recovery.
- Result-file records include Termux internal error, shell exit code, stdout/stderr and execution correlation.
- Callback delivery and command execution can diverge; force-stopping Atlas does not imply the Termux command stopped.

Not yet demonstrated by the existing Experiment 5:
- Creating a user directory in a selected SAF tree through a generic Filesystem adapter.
- Creating a directory in Termux's private project area through the future CreateDirectory adapter.
- Race-safe CREATE_ONLY semantics for any of the three candidates.
- Reliable postcondition verification for CreateDirectory across provider/process failure.
- A stable opaque reference-resolution contract shared across adapters.

Important: the existing SAF result-folder experiment is evidence for result-file transport through a selected folder. It is not evidence that SAF can expose arbitrary selected document trees as normal Termux paths.

## 7. Provisional assessment (not a final selection)

| Candidate | Assessment for Termux-backed Project root | Assessment for user-selected shared documents | Status |
|---|---|---|---|
| SAF | Poor direct fit; URI is not a Termux path | Strong candidate | Conditional |
| Atlas app-specific storage | Poor fit; isolated from Termux by default | Poor fit for general shared documents | Suitable only for Atlas-private resources |
| Termux RUN_COMMAND | Strongest direct fit | Conditional; Termux must be able to access selected shared path | Candidate requiring real CreateDirectory validation |

This is a fit assessment, not a global ranking. The correct adapter depends on the resource kind and ownership boundary. Atlas may need multiple adapters behind one semantic Filesystem capability.

## 8. Recommended next validation sequence

Do not implement all three adapters now. Validate the target resource boundary first.

### Test A — Termux private project directory
- Use a disposable parent directory inside Termux home.
- Dispatch a fixed, safely parameterized operation through RUN_COMMAND.
- Test new child, existing child, invalid name, inaccessible parent, and Termux unavailable.
- Verify postcondition from Termux itself.
- Interrupt Atlas after dispatch and classify the eventual result.
- Record whether CREATE_ONLY is race-safe and whether UNKNOWN is handled correctly.

### Test B — SAF-selected shared document tree
- Use a disposable tree selected through ACTION_OPEN_DOCUMENT_TREE.
- Create a child directory through provider APIs.
- Verify by querying the returned document URI and reopening it.
- Test duplicate name, revoked grant, provider failure, and provider returning null/unsupported result.
- Do not translate the URI into a Termux path unless a separate, validated bridge exists.

### Test C — Atlas app-specific directory
- Create under Atlas-owned app-specific storage.
- Verify behavior after process restart and app data clearing/uninstall assumptions.
- Confirm it is intentionally not treated as a Termux Project root.

For each test record device/API, Android build, Termux version/configuration (where applicable), exact parent reference kind, permission state, steps, observed result, postcondition evidence, logs, and decision.

## 9. Open decisions

1. Is G2 CreateDirectory intended to target a Termux Project root, a user-selected shared tree, or both through separate location kinds?
2. What canonical RootReference types will Project/Filesystem own?
3. What is the resolution authority for each opaque reference?
4. Which DocumentsProvider implementations are in scope?
5. Is Termux a required dependency for the first Filesystem vertical slice, or only one adapter?
6. What is the expected behavior if a URI grant is revoked or a Termux path becomes unavailable?
7. What evidence is sufficient to mark CreateDirectory SUCCESS?
8. Does the canonical roadmap require the G2 Action Reality gate to prove Termux-backed execution specifically, or is adapter contract validation across resource kinds sufficient?

## 10. Decision

No production adapter is selected by this document.

The architecture-consistent direction is:
- preserve one semantic CreateDirectory Action;
- support distinct resource references and adapters where ownership/access semantics differ;
- keep SAF URIs, Android paths, Termux paths, and command transport out of Domain;
- verify postconditions before SUCCESS;
- preserve UNKNOWN when completion cannot be established;
- select the first real adapter only after the intended Project root/resource scope is confirmed and its test card passes.

## 11. References

Canonical Atlas source documents (repository main):
- `canonical/02_Capability_Model.md`
- `canonical/03_Action_Architecture.md`
- `canonical/04_Termux_Integration.md`
- `canonical/05_Project_Workspace.md`
- `canonical/09_Validation_Gates.md`
- `canonical/11_Roadmap_Sprints.md`

External platform documentation:
- Android data/storage overview: https://developer.android.com/training/data-storage
- Android Storage Access Framework: https://developer.android.com/guide/topics/providers/document-provider
- Termux RUN_COMMAND Intent (current wiki): https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent

End.
