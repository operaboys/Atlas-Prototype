package org.atlas.prototype.infrastructure.termux

import org.atlas.prototype.domain.files.*
import org.atlas.prototype.infrastructure.persistence.*
import org.junit.Assert.*
import org.junit.Test

class G2TermuxExecutionTest {
    private val executionId = "g2-execution-0001"
    private val parent = ParentLocationRef(
        G2TermuxProtocol.FIXTURE_REFERENCE_ID,
        LocationKind.TERMUX_PATH,
        ContextProvenance.EXPLICIT_SELECTION
    )
    private val request = DirectoryCreationRequest(
        ExecutionId(executionId), parent, "child-folder", ConflictPolicy.CREATE_ONLY
    )

    private fun seededStore(): FakeG2Store = FakeG2Store().apply {
        insertIfAbsent(
            DirectoryExecution(
                executionId = ExecutionId(executionId),
                request = DirectoryExecutionRequestSnapshot(
                    parent.referenceId, parent.kind, parent.provenance,
                    request.directoryName, request.conflictPolicy
                )
            )
        )
    }

    private fun register(
        store: FakeG2Store,
        phase: String,
        resultId: String = "result-" + phase.lowercase()
    ): G2PhaseDispatchIntent {
        val intent = G2PhaseDispatchIntent(
            executionId, phase, resultId, G2TermuxProtocol.CALLBACK_ACTION, 100L
        )
        assertEquals(G2PhaseIntentRegistration.REGISTERED, store.recordPhaseDispatchIntent(intent))
        return intent
    }

    private fun marker(
        intent: G2PhaseDispatchIntent,
        status: String,
        exitCode: Int,
        targetType: String = ""
    ): String {
        val expectedTarget = G2TermuxProtocol.FIXTURE_PARENT_PATH + "/" + request.directoryName
        return listOf(
            G2TermuxProtocol.MARKER_VERSION,
            "executionId=" + intent.executionId,
            "phase=" + intent.phase,
            "resultDirectoryId=" + intent.resultDirectoryId,
            "actionType=" + G2TermuxProtocol.ACTION_TYPE,
            "exitCode=" + exitCode,
            "status=" + status,
            "parentPath=" + G2TermuxProtocol.FIXTURE_PARENT_PATH,
            "targetPath=" + expectedTarget,
            "targetType=" + targetType
        ).joinToString("\n")
    }

    @Test
    fun invalidActionAndTupleDoNotCancelTimeoutOrReadResult() {
        val store = seededStore()
        val intent = register(store, G2TermuxProtocol.PARENT_PREFLIGHT)
        var reads = 0
        var cancellations = 0
        val resolver = G2RegisteredResultDirectoryResolver(store, G2ResultDirectoryAccess {
            reads++
            emptyMap()
        })
        val receiver = G2TermuxCallbackReceiver(
            store, resolver, G2TermuxResultParser(),
            G2PhaseTimeoutController { _, _ -> cancellations++ },
            G2TermuxPhaseContinuation { _, _, _ -> fail("Must not advance"); false },
            DirectoryExecutionEventSink { fail("Must not emit events") }
        )

        assertEquals(
            G2CallbackDisposition.REJECTED_ACTION,
            receiver.receive(G2TermuxCallbackEnvelope("wrong.action", executionId, intent.phase, intent.resultDirectoryId))
        )
        assertEquals(
            G2CallbackDisposition.REJECTED_CORRELATION,
            receiver.receive(G2TermuxCallbackEnvelope(
                G2TermuxProtocol.CALLBACK_ACTION, executionId, intent.phase, "stale-result"
            ))
        )
        assertEquals(0, cancellations)
        assertEquals(0, reads)
    }

    @Test
    fun validCallbackIsPersistedBeforeTimeoutCancellationAndExactResultRead() {
        val store = seededStore()
        val intent = register(store, G2TermuxProtocol.PARENT_PREFLIGHT)
        var cancellations = 0
        var reads = 0
        val resolver = G2RegisteredResultDirectoryResolver(store, G2ResultDirectoryAccess { id ->
            assertEquals(intent.resultDirectoryId, id)
            assertNotNull(store.acceptedAt(executionId, intent.phase))
            assertEquals(1, cancellations)
            reads++
            mapOf(G2TermuxProtocol.MARKER_FILE to marker(intent, "PARENT_READY", 0))
        })
        val receiver = G2TermuxCallbackReceiver(
            store, resolver, G2TermuxResultParser(),
            G2PhaseTimeoutController { id, phase ->
                assertNotNull(store.acceptedAt(id, phase))
                cancellations++
            },
            G2TermuxPhaseContinuation { _, phase, _ ->
                assertEquals(G2TermuxProtocol.CREATE, phase)
                true
            },
            DirectoryExecutionEventSink { }
        )

        assertEquals(
            G2CallbackDisposition.ACCEPTED_AND_ADVANCED,
            receiver.receive(G2TermuxCallbackEnvelope(
                G2TermuxProtocol.CALLBACK_ACTION, executionId, intent.phase, intent.resultDirectoryId
            ))
        )
        assertEquals(1, cancellations)
        assertEquals(1, reads)
    }

    @Test
    fun duplicateCallbackIsRejectedWithoutSecondReadOrTimeoutMutation() {
        val store = seededStore()
        val intent = register(store, G2TermuxProtocol.PARENT_PREFLIGHT)
        var reads = 0
        var cancellations = 0
        val resolver = G2RegisteredResultDirectoryResolver(store, G2ResultDirectoryAccess {
            reads++
            mapOf(G2TermuxProtocol.MARKER_FILE to marker(intent, "PARENT_READY", 0))
        })
        val receiver = G2TermuxCallbackReceiver(
            store, resolver, G2TermuxResultParser(),
            G2PhaseTimeoutController { _, _ -> cancellations++ },
            G2TermuxPhaseContinuation { _, _, _ -> true },
            DirectoryExecutionEventSink { }
        )
        val callback = G2TermuxCallbackEnvelope(
            G2TermuxProtocol.CALLBACK_ACTION, executionId, intent.phase, intent.resultDirectoryId
        )

        assertEquals(G2CallbackDisposition.ACCEPTED_AND_ADVANCED, receiver.receive(callback))
        assertEquals(G2CallbackDisposition.REJECTED_DUPLICATE_OR_STALE, receiver.receive(callback))
        assertEquals(1, reads)
        assertEquals(1, cancellations)
    }

    @Test
    fun adapterPersistsIntentBeforeTransportAndPassesTargetAsSeparateArgument() {
        val store = seededStore()
        val target = G2TermuxProtocol.FIXTURE_PARENT_PATH + "/" + request.directoryName
        var dispatched: G2TermuxCommand? = null
        val adapter = G2TermuxCreateDirectoryAdapter(
            store,
            G2ResultDirectoryAllocator { _, _ ->
                G2ResultDirectory("result-unique-001", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-unique-001")
            },
            G2TermuxCommandTransport { command ->
                assertNotNull(store.getExpectedPhase(executionId))
                dispatched = command
                G2TermuxTransportReceipt.ACCEPTED
            }
        )

        assertEquals(
            DirectoryDispatchReceipt.Accepted,
            adapter.dispatch(request, DirectoryExecutionEventSink { })
        )
        assertEquals(G2TermuxProtocol.PARENT_PREFLIGHT, store.getExpectedPhase(executionId)?.phase)
        assertNotNull(dispatched)
        assertEquals(target, dispatched?.arguments?.get(4))
        assertFalse(dispatched!!.arguments[1].contains(target))
        assertEquals(G2TermuxProtocol.CALLBACK_ACTION, dispatched?.callbackAction)
    }

    @Test
    fun adapterRejectsUnapprovedParentBeforeRecordingIntentOrDispatch() {
        val store = FakeG2Store()
        val invalidParent = ParentLocationRef("arbitrary-path", LocationKind.TERMUX_PATH, ContextProvenance.EXPLICIT_SELECTION)
        val invalidRequest = DirectoryCreationRequest(
            ExecutionId(executionId), invalidParent, "child-folder", ConflictPolicy.CREATE_ONLY
        )
        store.insertIfAbsent(
            DirectoryExecution(
                ExecutionId(executionId),
                request = DirectoryExecutionRequestSnapshot(
                    invalidParent.referenceId, invalidParent.kind, invalidParent.provenance,
                    invalidRequest.directoryName, invalidRequest.conflictPolicy
                )
            )
        )
        var dispatches = 0
        val adapter = G2TermuxCreateDirectoryAdapter(
            store,
            G2ResultDirectoryAllocator { _, _ ->
                G2ResultDirectory("result-unique-002", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-unique-002")
            },
            G2TermuxCommandTransport { dispatches++; G2TermuxTransportReceipt.ACCEPTED }
        )

        assertTrue(adapter.dispatch(invalidRequest, DirectoryExecutionEventSink { }) is DirectoryDispatchReceipt.Rejected)
        assertNull(store.getExpectedPhase(executionId))
        assertEquals(0, dispatches)
    }

    @Test
    fun startupRecoveryUsesOnlyExactRegisteredResultAndCanReconcileVerifiedTarget() {
        val store = seededStore()
        val intent = register(store, G2TermuxProtocol.VERIFY)
        var requestedDirectory: String? = null
        val resolver = G2RegisteredResultDirectoryResolver(store, G2ResultDirectoryAccess { id ->
            requestedDirectory = id
            mapOf(G2TermuxProtocol.MARKER_FILE to marker(intent, "VERIFIED", 0, "directory"))
        })
        val report = G2StartupRecoveryCoordinator(
            store, resolver, G2TermuxResultParser(), { 500L }
        ).recover()

        assertEquals(intent.resultDirectoryId, requestedDirectory)
        assertEquals(1, report.correlatedResults)
        assertEquals(1, report.reconciledSuccess)
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, store.get(ExecutionId(executionId))?.status)
        assertNull("Recovery must not fabricate a callback receipt.", store.acceptedAt(executionId, intent.phase))
    }

    @Test
    fun preparedExecutionWithoutPhaseIntentIsNotDispatchedOrScanned() {
        val store = seededStore()
        var reads = 0
        val resolver = G2RegisteredResultDirectoryResolver(store, G2ResultDirectoryAccess {
            reads++
            emptyMap()
        })
        val report = G2StartupRecoveryCoordinator(
            store, resolver, G2TermuxResultParser()
        ).recover()

        assertEquals(1, report.notStarted)
        assertEquals(0, reads)
        assertEquals(DirectoryExecutionStatus.PREPARED, store.get(ExecutionId(executionId))?.status)
    }

    @Test
    fun parserRejectsMarkerFromAnotherPhaseOrResultDirectory() {
        val store = seededStore()
        val intent = register(store, G2TermuxProtocol.CREATE)
        val parser = G2TermuxResultParser()
        val mismatched = marker(intent.copy(phase = G2TermuxProtocol.VERIFY), "CREATED", 0)
        assertNull(parser.parse(intent, mapOf(G2TermuxProtocol.MARKER_FILE to mismatched)))
        val duplicateKey = marker(intent, "CREATED", 0) + "\nphase=CREATE"
        assertNull(parser.parse(intent, mapOf(G2TermuxProtocol.MARKER_FILE to duplicateKey)))
    }

    @Test
    fun adapterArmsPhaseTimeoutAfterDurableIntentAndBeforeTransportDispatch() {
        val store = seededStore()
        val order = mutableListOf<String>()
        val scheduler = object : G2PhaseTimeoutScheduler {
            override fun arm(executionId: String, phase: String, onTimeout: () -> Unit): Boolean {
                assertNotNull(store.getExpectedPhase(executionId))
                order += "timeout"
                return true
            }
            override fun cancel(executionId: String, phase: String) = Unit
        }
        val adapter = G2TermuxCreateDirectoryAdapter(
            store = store,
            resultDirectories = G2ResultDirectoryAllocator { _, _ ->
                G2ResultDirectory("result-timeout-001", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-timeout-001")
            },
            transport = G2TermuxCommandTransport { order += "dispatch"; G2TermuxTransportReceipt.ACCEPTED },
            timeoutScheduler = scheduler
        )

        assertEquals(DirectoryDispatchReceipt.Accepted, adapter.dispatch(request, DirectoryExecutionEventSink { }))
        assertEquals(listOf("timeout", "dispatch"), order)
    }

    @Test
    fun adapterDoesNotDispatchWhenTimeoutCannotBeArmed() {
        val store = seededStore()
        var dispatches = 0
        var discarded = 0
        val events = mutableListOf<DirectoryExecutionEvent>()
        val scheduler = object : G2PhaseTimeoutScheduler {
            override fun arm(executionId: String, phase: String, onTimeout: () -> Unit) = false
            override fun cancel(executionId: String, phase: String) = Unit
        }
        val transport = object : G2TermuxCommandTransport {
            override fun dispatch(command: G2TermuxCommand): G2TermuxTransportReceipt {
                dispatches++
                return G2TermuxTransportReceipt.ACCEPTED
            }
            override fun discardPrepared(command: G2TermuxCommand) {
                discarded++
            }
        }
        val adapter = G2TermuxCreateDirectoryAdapter(
            store = store,
            resultDirectories = G2ResultDirectoryAllocator { _, _ ->
                G2ResultDirectory("result-timeout-002", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-timeout-002")
            },
            transport = transport,
            timeoutScheduler = scheduler
        )

        assertEquals(
            DirectoryDispatchReceipt.Accepted,
            adapter.dispatch(request, DirectoryExecutionEventSink { events += it })
        )
        assertEquals(0, dispatches)
        assertEquals(1, discarded)
        assertTrue(events.single() is DirectoryExecutionEvent.OutcomeUncertain)
        assertNotNull(store.getExpectedPhase(executionId))
    }

    private class FakeG2Store : G2ExecutionStore {
        private data class PhaseRow(
            val intent: G2PhaseDispatchIntent,
            var acceptedAt: Long? = null,
            var resolvedAt: Long? = null
        )
        private val executions = linkedMapOf<String, DirectoryExecution>()
        private val phases = linkedMapOf<String, MutableList<PhaseRow>>()

        override fun insertIfAbsent(execution: DirectoryExecution): Boolean {
            if (executions.containsKey(execution.executionId.value)) return false
            executions[execution.executionId.value] = execution
            return true
        }

        override fun get(executionId: ExecutionId): DirectoryExecution? = executions[executionId.value]

        override fun update(execution: DirectoryExecution): Boolean {
            val current = executions[execution.executionId.value] ?: return false
            if (current.revision != execution.revision) return false
            executions[execution.executionId.value] = execution.copy(revision = current.revision + 1)
            return true
        }

        override fun getUnfinished(): List<DirectoryExecution> =
            executions.values.filter {
                it.status == DirectoryExecutionStatus.PREPARED ||
                    it.status == DirectoryExecutionStatus.DISPATCHED ||
                    it.status == DirectoryExecutionStatus.UNKNOWN
            }

        override fun recordPhaseDispatchIntent(intent: G2PhaseDispatchIntent): G2PhaseIntentRegistration {
            if (intent.executionId.isBlank() || intent.phase.isBlank() ||
                intent.resultDirectoryId.isBlank() || intent.expectedAction.isBlank()
            ) return G2PhaseIntentRegistration.INVALID_INPUT
            if (!executions.containsKey(intent.executionId)) return G2PhaseIntentRegistration.EXECUTION_NOT_FOUND
            val rows = phases.getOrPut(intent.executionId) { mutableListOf() }
            val existing = rows.firstOrNull { it.intent.phase == intent.phase }
            if (existing != null) {
                return if (existing.intent.resultDirectoryId == intent.resultDirectoryId &&
                    existing.intent.expectedAction == intent.expectedAction
                ) G2PhaseIntentRegistration.ALREADY_REGISTERED else G2PhaseIntentRegistration.CONFLICT
            }
            if (rows.lastOrNull()?.resolvedAt == null && rows.isNotEmpty()) {
                return G2PhaseIntentRegistration.PREVIOUS_PHASE_PENDING
            }
            if (rows.any { it.intent.resultDirectoryId == intent.resultDirectoryId }) {
                return G2PhaseIntentRegistration.CONFLICT
            }
            rows += PhaseRow(intent)
            return G2PhaseIntentRegistration.REGISTERED
        }

        override fun acceptPhaseCallback(
            callback: G2PhaseCallback,
            acceptedAtEpochMillis: Long
        ): G2PhaseCallbackAcceptance {
            val execution = executions[callback.executionId]
                ?: return G2PhaseCallbackAcceptance.EXECUTION_NOT_FOUND
            if (execution.status == DirectoryExecutionStatus.SUCCEEDED ||
                execution.status == DirectoryExecutionStatus.FAILED
            ) return G2PhaseCallbackAcceptance.EXECUTION_TERMINAL
            val row = phases[callback.executionId]?.lastOrNull()
                ?: return G2PhaseCallbackAcceptance.NO_EXPECTED_PHASE
            if (row.intent.phase != callback.phase ||
                row.intent.resultDirectoryId != callback.resultDirectoryId
            ) return G2PhaseCallbackAcceptance.TUPLE_MISMATCH
            if (row.intent.expectedAction != callback.action) return G2PhaseCallbackAcceptance.ACTION_MISMATCH
            if (row.acceptedAt != null || row.resolvedAt != null) return G2PhaseCallbackAcceptance.DUPLICATE
            row.acceptedAt = acceptedAtEpochMillis
            return G2PhaseCallbackAcceptance.ACCEPTED
        }

        override fun markPhaseResolved(
            executionId: String,
            phase: String,
            resultDirectoryId: String,
            resolvedAtEpochMillis: Long
        ): G2PhaseResolution {
            if (!executions.containsKey(executionId)) return G2PhaseResolution.EXECUTION_NOT_FOUND
            val row = phases[executionId]?.lastOrNull() ?: return G2PhaseResolution.NO_EXPECTED_PHASE
            if (row.intent.phase != phase || row.intent.resultDirectoryId != resultDirectoryId) {
                return G2PhaseResolution.TUPLE_MISMATCH
            }
            if (row.resolvedAt != null) return G2PhaseResolution.ALREADY_RESOLVED
            if (row.acceptedAt == null) return G2PhaseResolution.CALLBACK_NOT_ACCEPTED
            row.resolvedAt = resolvedAtEpochMillis
            return G2PhaseResolution.RESOLVED
        }

        override fun markPhaseResolvedFromRecovery(
            executionId: String,
            phase: String,
            resultDirectoryId: String,
            resolvedAtEpochMillis: Long
        ): G2PhaseResolution {
            if (!executions.containsKey(executionId)) return G2PhaseResolution.EXECUTION_NOT_FOUND
            val row = phases[executionId]?.lastOrNull() ?: return G2PhaseResolution.NO_EXPECTED_PHASE
            if (row.intent.phase != phase || row.intent.resultDirectoryId != resultDirectoryId) {
                return G2PhaseResolution.TUPLE_MISMATCH
            }
            if (row.resolvedAt != null) return G2PhaseResolution.ALREADY_RESOLVED
            row.resolvedAt = resolvedAtEpochMillis
            return G2PhaseResolution.RESOLVED
        }


        override fun getExpectedPhase(executionId: String): G2PhaseDispatchIntent? =
            phases[executionId]?.lastOrNull()?.intent

        override fun getPhaseIntents(executionId: String): List<G2PhaseDispatchIntent> =
            phases[executionId]?.map { it.intent } ?: emptyList()

        fun acceptedAt(executionId: String, phase: String): Long? =
            phases[executionId]?.firstOrNull { it.intent.phase == phase }?.acceptedAt
    }
    @Test
    fun adapterPreflightRejectionDoesNotPersistPhaseIntentOrDispatch() {
        val store = seededStore()
        var dispatches = 0
        var discards = 0
        val transport = object : G2TermuxCommandTransport {
            override fun prepare(command: G2TermuxCommand): G2TermuxTransportPreparation {
                return G2TermuxTransportPreparation.RejectedBeforeIpc("RUN_COMMAND permission is missing.")
            }

            override fun dispatch(command: G2TermuxCommand): G2TermuxTransportReceipt {
                dispatches++
                return G2TermuxTransportReceipt.ACCEPTED
            }

            override fun discardPrepared(command: G2TermuxCommand) {
                discards++
            }
        }
        val adapter = G2TermuxCreateDirectoryAdapter(
            store,
            G2ResultDirectoryAllocator { _, _ ->
                G2ResultDirectory("result-preflight-rejected", G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-preflight-rejected")
            },
            transport
        )

        val result = adapter.dispatch(request, DirectoryExecutionEventSink { })

        assertTrue(result is DirectoryDispatchReceipt.Rejected)
        assertNull("Preflight rejection must happen before durable phase intent.", store.getExpectedPhase(executionId))
        assertEquals(0, dispatches)
        assertEquals(0, discards)
    }


}
