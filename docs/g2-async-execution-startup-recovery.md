# G2 — Durable execution repository and startup recovery

Status: Room persistence implemented and tested; application startup recovery integrated; generated Room schema committed.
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

The GitHub Actions run for startup recovery completed successfully:
- Workflow run: `41205708764`
- Commit under test: `6d7bda742058301643fba38ffc8ca5cf1f592523`
- Result: all job steps succeeded, including unit tests and Room schema export.

## Schema artifact

The exact KSP-generated Room schema JSON was downloaded from artifact `room-schema-v1` (artifact ID `13044368189`) produced by workflow run `41205708764`.

It is committed unchanged at:
`app/schemas/org.atlas.prototype.infrastructure.persistence.AtlasExecutionDatabase/1.json`

The generated file's SHA-256 is `51f7b884da15556ca146dd46b35b77cd256bd572290e71e2797699ee5a29fba4`. Its Git blob SHA is `557be30d265f3784d88875a7f0622972ebb4ac4d`. The Room identity hash is retained exactly as generated; it was not hand-authored.

## Boundaries still open

- No Termux CreateDirectory adapter is wired.
- No automatic retry or WorkManager dispatch is introduced.
- No resource-reference resolver or adapter-specific reconciliation verifier is introduced.
- The existing Experiment 5 SAF result-file recovery remains a separate prototype path and is not treated as proof of G2 execution completion.
- No final architecture decision is implied by this prototype integration.

## Completed sequence

1. Verify the CI run and download the generated Room schema artifact.
2. Commit the generated schema JSON unchanged.
3. Review startup recovery behavior and test evidence.

## Next sequence

Design the Termux adapter and exact-target verifier before implementation. The design must define how a dispatch is correlated to its original execution ID, what evidence is authoritative for success or failure, how ambiguity remains UNKNOWN, and how duplicate dispatch is prevented. Do not introduce automatic retry as a substitute for reconciliation.
