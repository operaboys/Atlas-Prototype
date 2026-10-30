# G2 Vertical Slice A — Minimal Interface Proposal

Status: **INTERFACE PROPOSAL — not implemented; review required**
Scope: `CreateDirectory` with a fake adapter first.
Companion: `g2-vertical-slice-a-data-flow.md`.

## 1. Design constraints

This proposal is intentionally narrow. It defines only the seam needed to test one Action end-to-end. It does not define final Context, Project, Workspace, Location, capability registry, persistence, event bus or adapter framework APIs.

The domain layer must remain free of Android, Compose, SAF, Termux and filesystem implementation types. The selected real adapter will translate its own platform references at the infrastructure boundary.

## 2. Candidate domain types

The following are conceptual Kotlin-like declarations to make responsibilities reviewable. They are not committed production signatures.

```kotlin
@JvmInline
value class ExecutionId(val value: String)

@JvmInline
value class ActionType(val value: String)

@JvmInline
value class ActionVersion(val value: Int)

/** Opaque, typed reference. The concrete URI/path representation stays outside domain. */
data class ParentLocationRef(
    val referenceId: String,
    val kind: LocationKind,
    val provenance: ContextProvenance
)

enum class LocationKind {
    TERMUX_PATH,
    ANDROID_PATH,
    DOCUMENT_URI
}

enum class ContextProvenance {
    EXPLICIT_SELECTION
}

enum class ConflictPolicy {
    CREATE_ONLY
}

data class CreateDirectoryInput(
    val parent: ParentLocationRef,
    val directoryName: String,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.CREATE_ONLY
)
```

`referenceId` is an opaque identifier resolved by the infrastructure adapter; it is not assumed to be a raw path or URI string. The `LocationKind` values are candidate kinds for this prototype only, not a canonical closed enum.

## 3. Result and error model

```kotlin
enum class ActionStatus { SUCCESS, FAILURE, UNKNOWN }

enum class ActionErrorCategory {
    INVALID_INPUT,
    CONFLICT,
    PERMISSION_DENIED,
    CAPABILITY_UNAVAILABLE,
    FILESYSTEM_FAILURE,
    ADAPTER_REJECTED
}

enum class ActionErrorSource { VALIDATION, ADAPTER, RUNTIME }

data class ActionError(
    val category: ActionErrorCategory,
    val source: ActionErrorSource,
    val userMessage: String,
    val technicalDetails: String? = null
)

data class CreatedLocationRef(
    val referenceId: String,
    val kind: LocationKind
)

data class ActionResult(
    val executionId: ExecutionId,
    val actionType: ActionType,
    val actionVersion: ActionVersion,
    val status: ActionStatus,
    val summary: String,
    val createdLocation: CreatedLocationRef? = null,
    val error: ActionError? = null
)
```

Invariants:
- `SUCCESS` requires a non-null `createdLocation` and independently supported creation evidence.
- `FAILURE` carries a structured error; validation errors have source `VALIDATION` and must not dispatch.
- `UNKNOWN` means dispatch may have occurred but the outcome cannot be established. It is not interchangeable with `FAILURE`.
- Raw platform exceptions and private paths are not automatically exposed to the UI.

## 4. Port and use-case boundary

```kotlin
interface DirectoryCreationPort {
    suspend fun create(
        request: DirectoryCreationRequest
    ): DirectoryCreationOutcome
}

data class DirectoryCreationRequest(
    val executionId: ExecutionId,
    val parent: ParentLocationRef,
    val directoryName: String,
    val conflictPolicy: ConflictPolicy
)

sealed interface DirectoryCreationOutcome {
    data class Created(val location: CreatedLocationRef) : DirectoryCreationOutcome
    data object Conflict : DirectoryCreationOutcome
    data object PermissionDenied : DirectoryCreationOutcome
    data object CapabilityUnavailable : DirectoryCreationOutcome
    data class Failed(val safeReason: String? = null) : DirectoryCreationOutcome
    data object Unknown : DirectoryCreationOutcome
    data object RejectedBeforeDispatch : DirectoryCreationOutcome
}
```

The use case owns Action identity and orchestration:

```kotlin
class CreateDirectory(
    private val validator: CreateDirectoryValidator,
    private val port: DirectoryCreationPort,
    private val idGenerator: ExecutionIdGenerator
) {
    suspend fun execute(input: CreateDirectoryInput): ActionResult
}
```

The method signature is illustrative. Exact coroutine, dependency-injection and error-handling choices remain open. The use case must:
1. allocate a fresh `ExecutionId`;
2. validate the input and explicit parent reference;
3. return a validation failure without calling `port` when invalid;
4. call `port` only after validation succeeds;
5. map each outcome to a semantic `ActionResult` without leaking backend details.

## 5. Validation seam

```kotlin
interface CreateDirectoryValidator {
    suspend fun validate(input: CreateDirectoryInput): ValidationResult
}

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val error: ActionError) : ValidationResult
}
```

For the fake-adapter phase, validation must be deterministic and testable without Android. It checks the single-child-name rule, explicit provenance, supported candidate location kind and `CREATE_ONLY` policy. Existence/accessibility checks that require a real provider belong at the adapter boundary or a separately injected capability/location resolver; do not pretend a pure string validator can prove filesystem access.

## 6. Fake adapter contract

The fake adapter implements `DirectoryCreationPort` and supports deterministic configured outcomes:
- `Created` with a fake typed location reference;
- `Conflict`;
- `PermissionDenied`;
- `CapabilityUnavailable`;
- `Failed`;
- `Unknown`;
- `RejectedBeforeDispatch`.

It also records:
- invocation count;
- last request (with sensitive values excluded; this request has no content payload);
- executionId and parent reference;
- configured outcome.

Tests must assert that invalid input leaves invocation count at zero. A fake success proves only use-case/port/result wiring; it does not prove real filesystem behavior.

## 7. Presenter boundary

The presentation layer invokes the use case and maps `ActionResult` into screen state. It does not receive or construct `DirectoryCreationPort`, platform paths, SAF cursors, Termux Intents or shell strings.

Candidate screen state:

```kotlin
sealed interface CreateDirectoryUiState {
    data object Idle : CreateDirectoryUiState
    data object Validating : CreateDirectoryUiState
    data object Running : CreateDirectoryUiState
    data class Finished(val result: ActionResult) : CreateDirectoryUiState
}
```

The first slice need not expose a cancel action. Duplicate submissions should be disabled while an invocation is active; this is a presentation guard, not the authoritative conflict check.

## 8. Test-first implementation order

1. Add pure domain types and validator tests.
2. Add fake port and tests for success, validation rejection/no dispatch, conflict, adapter failure and Unknown.
3. Add use-case tests proving identity/correlation and outcome mapping.
4. Add presenter/UI wiring with no infrastructure dependency.
5. Run a dependency audit to confirm the UI/domain boundary.
6. Only then compare and select one real adapter for one supported location kind.

## 9. Deliberately unresolved

- Whether `referenceId` is resolved through an injected location registry, a one-shot selected URI, or another typed handle.
- Whether capability availability is supplied by a capability service or adapter readiness result.
- Exact persistence of executionId/results across process death.
- Final Kotlin package names, DI framework, coroutine dispatcher policy and serialization.
- Final sealed-class versus enum conventions.
- Real backend and location kinds supported in the first device test.

No production implementation should begin until this proposal and the test cases are reviewed together.
