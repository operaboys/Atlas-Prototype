# Atlas Prototype Logger Foundation and Maturity Charter

**Status:** Accepted architecture direction; implementation and production-readiness gates remain separate.

## Decision

The Logger/Observability foundation developed and validated in Atlas Prototype is the foundational implementation line for the main Atlas Logger. It is not disposable test-only instrumentation. The validated core should be carried forward and evolved rather than discarded and rewritten without cause.

This is a deliberate exception to the general rule that Prototype implementation choices are not automatically canonical. It does not canonize the entire Prototype app, UI scaffolding, adapters, database choices or experiment-specific implementation.

## What is intended to carry forward

- Canonical event envelope and typed payload contract
- Event taxonomy and truthful lifecycle semantics
- Producer boundaries and correlation model
- Sink abstractions and failure-isolation principles
- Validated reusable implementation and its tests
- Diagnostic coverage catalog and documented platform limitations

The core may be adapted to the main Atlas architecture, while semantic contracts and validation evidence remain traceable.

## Prototype acceptance

Prototype work prioritizes broad, high-fidelity observability of real experimental paths: application/process lifecycle, foreground/background work, Action/Execution flow, Termux dispatch and callbacks, timeout/failure/recovery, diagnostic-system health and event correlation.

Distinguish observed facts from inference. For example, Android may not deliver a callback when the app is force-stopped; the next launch may infer unexpected termination but cannot assert force-stop as the cause without evidence.

Prototype success means useful diagnostic coverage and validated behavior. It does not mean production security readiness.

## Main Atlas production gate

Before release, the carried-forward foundation must be completed and hardened for privacy enforcement, secret/content protection, protected storage and access boundaries, retention/deletion, backup exclusion, export disclosure, resilience, resource bounds, performance and release/device validation.

## Non-negotiable constraints in both stages

- Never collect passwords, credentials, access tokens, private keys, passphrases or other secrets.
- Do not persist raw stdout/stderr, sensitive terminal input, private file content or raw exception messages as diagnostics.
- Broader diagnostic detail is safe typed metadata. Any test-only special handling must use synthetic fixtures and remain out of production defaults.
- Existing Event Contract and Privacy Classification remain binding. Deferring production hardening does not waive their prohibitions.
- Do not infer that every catalogued event is already emitted. Source coverage and test evidence must be stated precisely.
- This charter authorizes no active database wiring, schema/bootstrap/migration change, workflow change, PR merge or production rollout.

## Sources of truth

- Notion Decision Records: ADR-OBS-026
- Notion Logger & Observability Design Plan and Contracts
- Notion Engineering Handoff for current branch/commit/CI evidence
- This document for Prototype-specific continuity guidance
