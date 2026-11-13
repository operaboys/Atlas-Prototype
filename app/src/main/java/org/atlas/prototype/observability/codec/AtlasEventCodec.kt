package org.atlas.prototype.observability.codec

import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.privacy.SafeMethodTokenPolicy
import org.atlas.prototype.observability.taxonomy.DiagnosticCode
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import java.util.UUID

sealed interface DecodeResult {
    data class Accepted(val snapshot: SafeEventSnapshot) : DecodeResult
    data object Invalid : DecodeResult
}

object AtlasEventCodec {
    private const val FORMAT = "ATLAS_EVENT_V1"

    fun encode(snapshot: SafeEventSnapshot): String {
        val e = snapshot.event
        val fields = linkedMapOf(
            "format" to FORMAT,
            "contractVersion" to e.contractVersion.toString(),
            "eventId" to e.eventId.toString(),
            "occurredAtEpochMs" to e.occurredAtEpochMs.toString(),
            "scope" to e.scope.name,
            "eventType" to e.eventType.name,
            "source" to e.source.name,
            "parentEventId" to (e.parentEventId?.toString() ?: ""),
            "actionId" to (e.actionId?.toString() ?: ""),
            "executionId" to (e.executionId?.toString() ?: ""),
            "severity" to e.severity.name,
            "recordingClass" to e.recordingClass.name,
            "phase" to (e.phase?.name ?: ""),
            "outcome" to (e.outcome?.name ?: ""),
            "diagnosticCode" to (e.diagnosticCode?.name ?: ""),
            "payloadKind" to e.payload.kind.name
        )
        when (val p = e.payload) {
            is LifecycleAttributes -> {
                fields["lifecycleKind"] = p.lifecycleKind.name
                fields["processState"] = p.processState.name
                fields["processId"] = p.processId?.toString() ?: ""
                fields["processInstanceId"] = p.processInstanceId?.toString() ?: ""
            }
            is ActionAttributes -> {
                fields["actionKind"] = p.actionKind.name
                fields["validationResult"] = p.validationResult.name
                fields["rejectionCode"] = p.rejectionCode?.name ?: ""
            }
            is ExecutionAttributes -> {
                fields["adapterCode"] = p.adapterCode.name
                fields["executionPhase"] = p.executionPhase.name
                fields["dispatchState"] = p.dispatchState.name
                fields["attempt"] = p.attempt.toString()
                fields["timeoutMs"] = p.timeoutMs?.toString() ?: ""
                fields["exitCode"] = p.exitCode?.toString() ?: ""
            }
            is IntegrationCheckAttributes -> {
                fields["checkCode"] = p.checkCode.name
                fields["checkOutcome"] = p.checkOutcome.name
                fields["capabilityCode"] = p.capabilityCode.name
            }
            is RecoveryAttributes -> {
                fields["recoveryStage"] = p.recoveryStage.name
                fields["recoveryDecision"] = p.recoveryDecision.name
                fields["inspectedCount"] = p.inspectedCount.toString()
                fields["reconciledCount"] = p.reconciledCount.toString()
            }
            is DiagnosticErrorAttributes -> {
                fields["exceptionKind"] = p.exceptionKind.name
                fields["causeKinds"] = p.causeKinds.joinToString(",") { it.name }
                fields["sanitizedFrames"] = p.sanitizedFrames.joinToString(";") {
                    "${it.componentCode.name}~${it.methodToken}~${it.lineNumber}"
                }
                fields["errorDiagnosticCode"] = p.diagnosticCode.name
                fields["retryable"] = p.retryable.toString()
                fields["causeChainTruncated"] = p.causeChainTruncated.toString()
                fields["framesTruncated"] = p.framesTruncated.toString()
                fields["metadataOmitted"] = p.metadataOmitted.toString()
            }
            is StorageOperationAttributes -> {
                fields["storeKind"] = p.storeKind.name
                fields["operationCode"] = p.operationCode.name
                fields["durationMs"] = p.durationMs.toString()
                fields["resultCode"] = p.resultCode.name
            }
            is QueueHealthAttributes -> {
                fields["queueCode"] = p.queueCode.name
                fields["queueState"] = p.queueState.name
                fields["depthBucket"] = p.depthBucket.name
                fields["droppedCount"] = p.droppedCount.toString()
            }
            is PerformanceAttributes -> {
                fields["metricCode"] = p.metricCode.name
                fields["durationMs"] = p.durationMs.toString()
                fields["countBucket"] = p.countBucket.name
            }
        }
        return fields.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    fun decode(encoded: String): DecodeResult {
        return try {
        if (encoded.isEmpty() || encoded.length > 32_768) return DecodeResult.Invalid
        val fields = LinkedHashMap<String, String>()
        encoded.split('\n').forEach { line ->
            val split = line.indexOf('=')
            if (split <= 0) return DecodeResult.Invalid
            val key = line.substring(0, split)
            if (fields.put(key, line.substring(split + 1)) != null) return DecodeResult.Invalid
        }
        if (fields["format"] != FORMAT) return DecodeResult.Invalid
        val payloadKind = enumValue<PayloadKind>(fields["payloadKind"]) ?: return DecodeResult.Invalid
        val common = setOf(
            "format", "contractVersion", "eventId", "occurredAtEpochMs", "scope", "eventType",
            "source", "parentEventId", "actionId", "executionId", "severity", "recordingClass",
            "phase", "outcome", "diagnosticCode", "payloadKind"
        )
        val payloadKeys = when (payloadKind) {
            PayloadKind.LIFECYCLE -> setOf("lifecycleKind", "processState", "processId", "processInstanceId")
            PayloadKind.ACTION -> setOf("actionKind", "validationResult", "rejectionCode")
            PayloadKind.EXECUTION -> setOf("adapterCode", "executionPhase", "dispatchState", "attempt", "timeoutMs", "exitCode")
            PayloadKind.INTEGRATION_CHECK -> setOf("checkCode", "checkOutcome", "capabilityCode")
            PayloadKind.RECOVERY -> setOf("recoveryStage", "recoveryDecision", "inspectedCount", "reconciledCount")
            PayloadKind.DIAGNOSTIC_ERROR -> setOf("exceptionKind", "causeKinds", "sanitizedFrames", "errorDiagnosticCode", "retryable", "causeChainTruncated", "framesTruncated", "metadataOmitted")
            PayloadKind.STORAGE_OPERATION -> setOf("storeKind", "operationCode", "durationMs", "resultCode")
            PayloadKind.QUEUE_HEALTH -> setOf("queueCode", "queueState", "depthBucket", "droppedCount")
            PayloadKind.PERFORMANCE -> setOf("metricCode", "durationMs", "countBucket")
        }
        val expectedKeys = common + payloadKeys
        val legacyLifecycleKeys = common + setOf("lifecycleKind", "processState")
        if (fields.keys != expectedKeys &&
            !(payloadKind == PayloadKind.LIFECYCLE && fields.keys == legacyLifecycleKeys)
        ) return DecodeResult.Invalid
        if (payloadKind == PayloadKind.LIFECYCLE) {
            val hasProcessId = fields.containsKey("processId")
            val hasProcessInstanceId = fields.containsKey("processInstanceId")
            if (hasProcessId != hasProcessInstanceId) return DecodeResult.Invalid
            if (hasProcessId) {
                val rawPid = fields["processId"]!!
                val rawInstanceId = fields["processInstanceId"]!!
                if (rawPid.isEmpty() != rawInstanceId.isEmpty()) return DecodeResult.Invalid
                if (rawPid.isNotEmpty() && rawPid.toIntOrNull() == null) return DecodeResult.Invalid
                if (rawInstanceId.isNotEmpty() && runCatching { UUID.fromString(rawInstanceId) }.getOrNull() == null) {
                    return DecodeResult.Invalid
                }
            }
        }
        if (payloadKind == PayloadKind.EXECUTION &&
            (!isValidOptionalLong(fields, "timeoutMs") || !isValidOptionalInt(fields, "exitCode"))
        ) return DecodeResult.Invalid
        if (fields["phase"]!!.isNotEmpty() && enumValue<EventPhase>(fields["phase"]) == null) return DecodeResult.Invalid
        if (fields["outcome"]!!.isNotEmpty() && enumValue<EventOutcome>(fields["outcome"]) == null) return DecodeResult.Invalid
        if (fields["diagnosticCode"]!!.isNotEmpty() && enumValue<DiagnosticCode>(fields["diagnosticCode"]) == null) return DecodeResult.Invalid
        if (fields["rejectionCode"]?.isNotEmpty() == true && enumValue<DiagnosticCode>(fields["rejectionCode"]) == null) return DecodeResult.Invalid

        val payload: EventPayload = when (payloadKind) {
            PayloadKind.LIFECYCLE -> LifecycleAttributes(
                requiredEnum<LifecycleKind>(fields, "lifecycleKind") ?: return DecodeResult.Invalid,
                requiredEnum<ProcessState>(fields, "processState") ?: return DecodeResult.Invalid,
                fields["processId"]?.takeIf { it.isNotEmpty() }?.toIntOrNull(),
                fields["processInstanceId"]?.takeIf { it.isNotEmpty() }?.let {
                    runCatching { UUID.fromString(it) }.getOrNull()
                }
            )
            PayloadKind.ACTION -> ActionAttributes(
                requiredEnum<ActionKind>(fields, "actionKind") ?: return DecodeResult.Invalid,
                requiredEnum<ValidationResult>(fields, "validationResult") ?: return DecodeResult.Invalid,
                optionalEnum<DiagnosticCode>(fields, "rejectionCode")
            )
            PayloadKind.EXECUTION -> ExecutionAttributes(
                requiredEnum<AdapterCode>(fields, "adapterCode") ?: return DecodeResult.Invalid,
                requiredEnum<ExecutionPhase>(fields, "executionPhase") ?: return DecodeResult.Invalid,
                requiredEnum<DispatchState>(fields, "dispatchState") ?: return DecodeResult.Invalid,
                fields["attempt"]?.toIntOrNull() ?: return DecodeResult.Invalid,
                optionalLong(fields, "timeoutMs"),
                optionalInt(fields, "exitCode")
            )
            PayloadKind.INTEGRATION_CHECK -> IntegrationCheckAttributes(
                requiredEnum<IntegrationCheckCode>(fields, "checkCode") ?: return DecodeResult.Invalid,
                requiredEnum<CheckOutcome>(fields, "checkOutcome") ?: return DecodeResult.Invalid,
                requiredEnum<CapabilityCode>(fields, "capabilityCode") ?: return DecodeResult.Invalid
            )
            PayloadKind.RECOVERY -> RecoveryAttributes(
                requiredEnum<RecoveryStage>(fields, "recoveryStage") ?: return DecodeResult.Invalid,
                requiredEnum<RecoveryDecision>(fields, "recoveryDecision") ?: return DecodeResult.Invalid,
                fields["inspectedCount"]?.toIntOrNull() ?: return DecodeResult.Invalid,
                fields["reconciledCount"]?.toIntOrNull() ?: return DecodeResult.Invalid
            )
            PayloadKind.DIAGNOSTIC_ERROR -> {
                val causes = (fields["causeKinds"] ?: return DecodeResult.Invalid).let { encodedCauses ->
                    if (encodedCauses.isEmpty()) emptyList()
                    else encodedCauses.split(',').map { token ->
                        enumValue<ExceptionKind>(token) ?: return DecodeResult.Invalid
                    }
                }
                val frames = parseFrames(fields["sanitizedFrames"] ?: return DecodeResult.Invalid)
                    ?: return DecodeResult.Invalid
                DiagnosticErrorAttributes(
                    requiredEnum<ExceptionKind>(fields, "exceptionKind") ?: return DecodeResult.Invalid,
                    causes,
                    frames,
                    requiredEnum<DiagnosticCode>(fields, "errorDiagnosticCode") ?: return DecodeResult.Invalid,
                    requiredBoolean(fields, "retryable") ?: return DecodeResult.Invalid,
                    requiredBoolean(fields, "causeChainTruncated") ?: return DecodeResult.Invalid,
                    requiredBoolean(fields, "framesTruncated") ?: return DecodeResult.Invalid,
                    requiredBoolean(fields, "metadataOmitted") ?: return DecodeResult.Invalid
                )
            }
            PayloadKind.STORAGE_OPERATION -> StorageOperationAttributes(
                requiredEnum<StoreKind>(fields, "storeKind") ?: return DecodeResult.Invalid,
                requiredEnum<StorageOperationCode>(fields, "operationCode") ?: return DecodeResult.Invalid,
                fields["durationMs"]?.toLongOrNull() ?: return DecodeResult.Invalid,
                requiredEnum<OperationResultCode>(fields, "resultCode") ?: return DecodeResult.Invalid
            )
            PayloadKind.QUEUE_HEALTH -> QueueHealthAttributes(
                requiredEnum<QueueCode>(fields, "queueCode") ?: return DecodeResult.Invalid,
                requiredEnum<QueueState>(fields, "queueState") ?: return DecodeResult.Invalid,
                requiredEnum<QueueDepthBucket>(fields, "depthBucket") ?: return DecodeResult.Invalid,
                fields["droppedCount"]?.toLongOrNull() ?: return DecodeResult.Invalid
            )
            PayloadKind.PERFORMANCE -> PerformanceAttributes(
                requiredEnum<MetricCode>(fields, "metricCode") ?: return DecodeResult.Invalid,
                fields["durationMs"]?.toLongOrNull() ?: return DecodeResult.Invalid,
                requiredEnum<CountBucket>(fields, "countBucket") ?: return DecodeResult.Invalid
            )
        }

        val event = AtlasEvent(
            contractVersion = fields["contractVersion"]?.toIntOrNull() ?: return DecodeResult.Invalid,
            eventId = parseUuid(fields["eventId"]) ?: return DecodeResult.Invalid,
            occurredAtEpochMs = fields["occurredAtEpochMs"]?.toLongOrNull() ?: return DecodeResult.Invalid,
            scope = requiredEnum<EventScope>(fields, "scope") ?: return DecodeResult.Invalid,
            eventType = requiredEnum<EventType>(fields, "eventType") ?: return DecodeResult.Invalid,
            source = requiredEnum<ComponentCode>(fields, "source") ?: return DecodeResult.Invalid,
            parentEventId = parseOptionalUuid(fields["parentEventId"]) ?: if (fields["parentEventId"] != "") return DecodeResult.Invalid else null,
            actionId = parseOptionalUuid(fields["actionId"]) ?: if (fields["actionId"] != "") return DecodeResult.Invalid else null,
            executionId = parseOptionalUuid(fields["executionId"]) ?: if (fields["executionId"] != "") return DecodeResult.Invalid else null,
            severity = requiredEnum<EventSeverity>(fields, "severity") ?: return DecodeResult.Invalid,
            recordingClass = requiredEnum<RecordingClass>(fields, "recordingClass") ?: return DecodeResult.Invalid,
            phase = optionalEnum<EventPhase>(fields, "phase"),
            outcome = optionalEnum<EventOutcome>(fields, "outcome"),
            diagnosticCode = optionalEnum<DiagnosticCode>(fields, "diagnosticCode"),
            payload = payload
        )
        if (AtlasEventValidator.validate(event) !is EventValidationResult.Valid) return DecodeResult.Invalid
        val captured = SafeEventSnapshot.capture(event)
        if (captured is SnapshotResult.Accepted) DecodeResult.Accepted(captured.snapshot) else DecodeResult.Invalid
        } catch (_: Throwable) {
            DecodeResult.Invalid
        }
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String?): T? =
        if (value.isNullOrEmpty()) null else runCatching { enumValueOf<T>(value) }.getOrNull()

    private inline fun <reified T : Enum<T>> requiredEnum(fields: Map<String, String>, key: String): T? =
        enumValue<T>(fields[key])

    private inline fun <reified T : Enum<T>> optionalEnum(fields: Map<String, String>, key: String): T? =
        if (fields[key].isNullOrEmpty()) null else enumValue<T>(fields[key])

    private fun requiredBoolean(fields: Map<String, String>, key: String): Boolean? =
        when (fields[key]) { "true" -> true; "false" -> false; else -> null }

    private fun isValidOptionalLong(fields: Map<String, String>, key: String): Boolean =
        fields[key].isNullOrEmpty() || fields[key]?.toLongOrNull() != null

    private fun isValidOptionalInt(fields: Map<String, String>, key: String): Boolean =
        fields[key].isNullOrEmpty() || fields[key]?.toIntOrNull() != null

    private fun optionalLong(fields: Map<String, String>, key: String): Long? =
        if (fields[key].isNullOrEmpty()) null else fields[key]?.toLongOrNull()

    private fun optionalInt(fields: Map<String, String>, key: String): Int? =
        if (fields[key].isNullOrEmpty()) null else fields[key]?.toIntOrNull()

    private fun parseUuid(value: String?): UUID? = value?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    private fun parseOptionalUuid(value: String?): UUID? = if (value.isNullOrEmpty()) null else parseUuid(value)

    private fun parseFrames(value: String): List<SanitizedStackFrame>? {
        if (value.isEmpty()) return emptyList()
        return value.split(';').map { item ->
            val parts = item.split('~')
            if (parts.size != 3) return null
            val component = enumValue<ComponentCode>(parts[0]) ?: return null
            val method = parts[1]
            if (!SafeMethodTokenPolicy.allows(method)) return null
            val line = parts[2].toIntOrNull() ?: return null
            if (line < 0) return null
            SanitizedStackFrame(component, method, line)
        }
    }
}
