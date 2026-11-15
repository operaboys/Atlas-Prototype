package org.atlas.prototype.observability.model

import java.util.UUID

sealed interface EventPayload {
    val kind: PayloadKind
}

data class LifecycleAttributes(
    val lifecycleKind: LifecycleKind,
    val processState: ProcessState,
    val processId: Int? = null,
    val processInstanceId: UUID? = null
) : EventPayload { override val kind = PayloadKind.LIFECYCLE }

data class ActionAttributes(
    val actionKind: ActionKind,
    val validationResult: ValidationResult,
    val rejectionCode: DiagnosticCode? = null
) : EventPayload { override val kind = PayloadKind.ACTION }

data class ExecutionAttributes(
    val adapterCode: AdapterCode,
    val executionPhase: ExecutionPhase,
    val dispatchState: DispatchState,
    val attempt: Int,
    val timeoutMs: Long? = null,
    val exitCode: Int? = null
) : EventPayload { override val kind = PayloadKind.EXECUTION }

data class IntegrationCheckAttributes(
    val checkCode: IntegrationCheckCode,
    val checkOutcome: CheckOutcome,
    val capabilityCode: CapabilityCode
) : EventPayload { override val kind = PayloadKind.INTEGRATION_CHECK }

data class RecoveryAttributes(
    val recoveryStage: RecoveryStage,
    val recoveryDecision: RecoveryDecision,
    val inspectedCount: Int,
    val reconciledCount: Int
) : EventPayload { override val kind = PayloadKind.RECOVERY }

data class SanitizedStackFrame(
    val componentCode: ComponentCode,
    val methodToken: String,
    val lineNumber: Int
)

data class DiagnosticErrorAttributes(
    val exceptionKind: ExceptionKind,
    val causeKinds: List<ExceptionKind>,
    val sanitizedFrames: List<SanitizedStackFrame>,
    val diagnosticCode: DiagnosticCode,
    val retryable: Boolean,
    val causeChainTruncated: Boolean = false,
    val framesTruncated: Boolean = false,
    val metadataOmitted: Boolean = false
) : EventPayload { override val kind = PayloadKind.DIAGNOSTIC_ERROR }

data class StorageOperationAttributes(
    val storeKind: StoreKind,
    val operationCode: StorageOperationCode,
    val durationMs: Long,
    val resultCode: OperationResultCode
) : EventPayload { override val kind = PayloadKind.STORAGE_OPERATION }

data class QueueHealthAttributes(
    val queueCode: QueueCode,
    val queueState: QueueState,
    val depthBucket: QueueDepthBucket,
    val droppedCount: Long
) : EventPayload { override val kind = PayloadKind.QUEUE_HEALTH }

data class PerformanceAttributes(
    val metricCode: MetricCode,
    val durationMs: Long,
    val countBucket: CountBucket
) : EventPayload { override val kind = PayloadKind.PERFORMANCE }
