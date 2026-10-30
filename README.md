# Atlas Prototype

A deliberately small Android experiment to validate integration boundaries from the Atlas architecture. This repository is a validation workspace, not the canonical Atlas application.

## Current experiment

Experiment 5 evaluates Termux `RUN_COMMAND`, callback delivery, and recovery of completed results through Termux result files and Android's Storage Access Framework (SAF).

- [Experiment 5 — callback and result-file recovery evidence](docs/experiment-05-result-recovery.md)
- [G2 — Execution / Action Reality test card](docs/g2-action-reality-test-card.md)
- [G2 — Action Contract Design (candidate)](docs/g2-action-contract-design.md)
- [G2 — Canonical architecture cross-check](docs/g2-canonical-crosscheck.md)
- [G2 — Measurable Action test scenarios](docs/g2-action-test-scenarios.md)
- [G2 — Vertical Slice A: CreateDirectory scope](docs/g2-vertical-slice-a-createdirectory.md)
- [G2 — Vertical Slice A: dependency and data flow](docs/g2-vertical-slice-a-data-flow.md)
- [G2 — Vertical Slice A: minimal interface proposal](docs/g2-vertical-slice-a-interfaces.md)
- [CreateDirectory domain implementation](app/src/main/java/org/atlas/prototype/domain/files/)
- [CreateDirectory fake-adapter unit tests](app/src/test/java/org/atlas/prototype/domain/files/)

Experiment 5 demonstrates result-file recovery in the recorded device scenarios. G2 documents are design and test drafts; they do not mean G2 has passed or authorize skipping review before implementation.

## Scope

- Native Android app using Kotlin and Jetpack Compose.
- Device experiments against the installed Termux app.
- Evidence-led validation of individual integration assumptions.
- APK builds through GitHub Actions for phone-only development.

## Non-goals

This prototype is not the Atlas application architecture and is not a substitute for the canonical design documents in `operaboys/Project-Atlas`. Do not treat prototype implementation choices as final architecture decisions.

## Device prerequisites

The test device must have a compatible Termux installation. The RUN_COMMAND path may require enabling external-app execution in Termux and granting the Android permission requested by the app. These prerequisites must be validated on-device; a successful CI build does not prove runtime integration.

## Build

Push to `main` or manually run the **Build APK** workflow. The debug APK is uploaded as a GitHub Actions artifact.
