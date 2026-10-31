# G2 Stage A — Boundary Audit

Status: reviewed after the 13-scenario CreateDirectory contract suite passed.
Scope: current Atlas-Prototype `main`; this is a prototype audit, not a canonical architecture amendment.

## Confirmed boundaries

- `domain.files` contains the action contract, validator, use case, and port.
- Domain code has no imports from Android, AndroidX, Compose, SAF, or Termux.
- The use case validates before calling the port.
- The port receives a semantic request and returns semantic outcomes; it does not expose Android or Termux types.
- Presentation constructs the demo request and invokes the use case.
- The fake infrastructure adapter returns a clearly fake location reference and performs no storage operation.
- MainActivity currently hosts both the G2 demo and the earlier Experiment 5 Termux/SAF harness. This is acceptable as prototype scaffolding, but should not be copied as the final production composition structure.

## Contract test coverage

The current suite covers:
- structured success and request forwarding;
- invalid name, blank parent, and implicitly resolved parent rejected before port dispatch;
- slash/backslash and control-character rejection;
- conflict, permission denied, capability unavailable, adapter rejection, and runtime failure mapping;
- thrown adapter exception resulting in UNKNOWN;
- explicit UNKNOWN preservation;
- fresh execution IDs.

The user confirmed both latest GitHub Actions runs passed. This audit records that confirmation; it does not independently reproduce the CI run.

## Findings and limits

1. **No platform leakage into Domain was found** in the reviewed files.
2. **Parent reference resolution is deliberately unresolved.** `ParentLocationRef.referenceId` is opaque. The fake adapter does not establish how a real adapter resolves a SAF document URI, Android path, or Termux path.
3. **LocationKind currently names three possible representations** (`TERMUX_PATH`, `ANDROID_PATH`, `DOCUMENT_URI`), but there is no real adapter contract proving that all three are supported or interchangeable.
4. **Explicit selection is enforced at the action boundary.** `ACTIVE_CONTEXT_RESOLUTION` is represented and rejected by validation. Any future provenance values must be reviewed and tested explicitly.
5. **Unknown is preserved when the outcome cannot be confirmed.** This is important for operations where dispatch or completion may have happened despite loss of confirmation.
6. **The fake success is not evidence of filesystem success.** Its reference is synthetic and must never be presented as a real URI or path.

## Decisions retained

- Keep `CREATE_ONLY`; do not silently overwrite or merge.
- Keep validation separate from platform execution.
- Keep platform-specific reference resolution inside infrastructure adapters, not Domain.
- Do not add a real adapter until its reference-resolution and capability behavior are specified.
- Do not treat a callback, dispatch acceptance, or a fake adapter response as proof that a real directory exists.

## Next work item: adapter capability and reference-resolution comparison

Before implementing a real adapter, compare these candidate execution surfaces against the same semantic contract:
- Android Storage Access Framework (document tree/document URI);
- Android app-private filesystem paths;
- Termux RUN_COMMAND with a Termux filesystem path.

For each candidate, document: how the parent reference is obtained and resolved; whether create-only behavior can be guaranteed; permission/persistence model; result verification; conflict detection; failure and UNKNOWN cases; and whether the surface fits the intended Atlas user-visible scope.

No candidate is selected by this audit. A recommendation requires the comparison evidence and the canonical G2 requirements.
