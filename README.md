# Atlas Prototype

A deliberately small Android experiment to validate integration boundaries from the Atlas architecture. This repository is a validation workspace, not the canonical Atlas application.

## Current experiment

Experiment 5 evaluates Termux `RUN_COMMAND`, callback delivery, and recovery of completed results through Termux result files and Android's Storage Access Framework (SAF).

- [Experiment 5 — callback and result-file recovery evidence](docs/experiment-05-result-recovery.md)
- [G2 — Execution / Action Reality test card](docs/g2-action-reality-test-card.md)

Experiment 5 demonstrates result-file recovery in the recorded device scenarios. It does not settle the final Atlas execution adapter, Action architecture, terminal/PTY design, persistence model, or large-output transport.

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
