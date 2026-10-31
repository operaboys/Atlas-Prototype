# G2 — Durable execution repository and startup recovery

Status: Room persistence implemented and tested; application startup recovery integrated.
Repository: `operaboys/Atlas-Prototype`, branch `main`.

## Startup behavior

The application owns one Room database named `atlas-executions.db` and exposes its Room-backed repository. On process startup, recovery runs on a dedicated single-thread executor, never on the main thread.

The recovery pass enumerates only PREPARED, DISPATCHED, and UNKNOWN records. PREPARED and DISPATCHED are changed to UNKNOWN using the domain reducer and the repository's revision-guarded update. UNKNOWN remains unchanged. Terminal records are not returned by the unfinished query and are never rewritten.

This is intentionally not a retry mechanism. A crash can happen before or after the external dispatch boundary; startup cannot infer which. No operation is automatically dispatched again. Adapter-specific, execution-ID-correlated evidence is required before UNKNOWN can become SUCCEEDED or FAILED.

## Tests

- PREPARED and DISPATCHED become UNKNOWN.
- UNKNOWN remains UNKNOWN.
- SUCCEEDED and FAILED remain terminal.
- A second recovery pass is idempotent.
- Existing Room repository tests continue to cover persistence, revisions, and close/reopen behavior.

## Schema artifact

The G2 test workflow uploads the KSP-generated Room schema as the `room-schema-v1` artifact. Commit the exact generated JSON from that artifact; do not hand-author or synthesize the Room identity hash.

## Boundaries still open

- No Termux CreateDirectory adapter is wired.
- No automatic retry or WorkManager dispatch is introduced.
- No resource-reference resolver or adapter-specific reconciliation verifier is introduced.
- The existing Experiment 5 SAF result-file recovery remains a separate prototype path and is not treated as proof of G2 execution completion.
- No final architecture decision is implied by this prototype integration.

## Next sequence

1. Verify the CI run and download the generated Room schema artifact.
2. Commit the generated schema JSON unchanged.
3. Review startup recovery behavior and test evidence.
4. Only after that, design the Termux adapter and exact-target verifier.
