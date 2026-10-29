# Atlas Prototype

A deliberately small Android experiment to validate one integration boundary from the Atlas architecture: requesting a harmless command through Termux's documented RUN_COMMAND interface and presenting the returned result.

## Scope

- Native Android app using Kotlin and Jetpack Compose.
- One explicit user action to request `printf 'Atlas OK\\n'` from Termux.
- Display the command result or a useful failure state.
- Build an APK with GitHub Actions so development can proceed from a phone.

## Non-goals

This is not the Atlas application architecture and does not settle the final execution adapter, terminal/PTY design, module layout, persistence, or large-output transport. It is a validation prototype only.

## Device prerequisites

The test device must have a compatible Termux installation. The RUN_COMMAND path may require enabling external-app execution in Termux and granting the Android permission requested by the app. These prerequisites must be validated on-device; a successful CI build does not prove runtime integration.

## Build

Push to `main` or manually run the **Build APK** workflow. The debug APK is uploaded as a GitHub Actions artifact.
