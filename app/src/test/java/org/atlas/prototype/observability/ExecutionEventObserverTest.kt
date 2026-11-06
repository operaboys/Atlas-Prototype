package org.atlas.prototype.observability

import org.atlas.prototype.domain.files.*
import org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter
import org.atlas.prototype.observability.model.*
import org.atlas.prototype.observability.validation.AtlasEventValidator
import org.atlas.prototype.observability.validation.EventValidationResult
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ExecutionEventObserverTest {
    private class Ids : ExecutionIdGenerator {
        override fun newId() = ExecutionId(UUID.randomUUID().toString())
    }

    private fun input() = CreateDirectoryInput(
        parent = ParentLocationRef("P3_SECRET_PARENT_REFERENCE", LocationKind.TERMUX_PATH, ContextProvenance.EXPLICIT_SELECTION),
        directoryName = "P2_SECRET_DIRECTORY_NAME"
    )

    private val location = CreatedLocationRef("opaque-created-location", LocationKind.TERMUX_PATH)

    private fun coordinator(
        observer: ExecutionEventObserver,
        port: AsyncDirectoryCreationPort
    ) = AsyncCreateDirectoryCoordinator(
        CreateDirectoryValidator(), port, InMemoryDirectoryExecutionRepository(), Ids(), observer
    )

    @Test fun mapsVerifiedCallbackCompletionToTypedExecutionEvent() {
        val events = mutableListOf<AtlasEvent>()
        val subject = coordinator(ExecutionEventObserver { events += it }, AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Accepted
        })

        val result = subject.submit(input())

        assertEquals(DirectoryExecutionStatus.SUCCEEDED, result.execution?.status)
        val completed = events.single { it.eventType == EventType.EXECUTION_COMPLETED }
        assertEquals(EventScope.EXECUTION, completed.scope)
        assertNull(completed.actionId)
        assertEquals(UUID.fromString(result.executionId.value), completed.executionId)
        assertEquals(EventPhase.COMPLETED, completed.phase)
        assertEquals(EventOutcome.SUCCESS, completed.outcome)
        assertEquals(RecordingClass.P1, completed.recordingClass)
        assertTrue(completed.payload is ExecutionAttributes)
        assertEquals(EventValidationResult.Valid, AtlasEventValidator.validate(completed))
    }

    @Test fun rejectionAndThrownDispatchRemainDistinctAndTyped() {
        val rejectedEvents = mutableListOf<AtlasEvent>()
        val rejected = coordinator(ExecutionEventObserver { rejectedEvents += it }, AsyncDirectoryCreationPort { _, _ ->
            DirectoryDispatchReceipt.Rejected("P2_SECRET_REASON")
        }).submit(input())
        assertEquals(DirectoryExecutionStatus.FAILED, rejected.execution?.status)
        assertTrue(rejectedEvents.any {
            it.eventType == EventType.EXECUTION_FAILED &&
                it.phase == EventPhase.FAILED && it.outcome == EventOutcome.FAILURE
        })

        val unknownEvents = mutableListOf<AtlasEvent>()
        val unknown = coordinator(ExecutionEventObserver { unknownEvents += it }, AsyncDirectoryCreationPort { _, _ ->
            throw IllegalStateException("P3_SECRET_EXCEPTION_MESSAGE")
        }).submit(input())
        assertEquals(DirectoryExecutionStatus.UNKNOWN, unknown.execution?.status)
        val dispatchUnknown = unknownEvents.single {
            it.eventType == EventType.EXECUTION_PHASE_CHANGED &&
                it.phase == EventPhase.UNKNOWN && it.outcome == EventOutcome.UNKNOWN
        }
        assertEquals(
            DispatchState.NOT_STARTED,
            (dispatchUnknown.payload as ExecutionAttributes).dispatchState
        )
        assertFalse(unknownEvents.any { it.eventType == EventType.EXECUTION_FAILED })
    }

    @Test fun earlyCallbackContradictedByRejectedReceiptStaysUnknown() {
        val events = mutableListOf<AtlasEvent>()
        val result = coordinator(ExecutionEventObserver { events += it }, AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Rejected("conflicting receipt")
        }).submit(input())

        assertEquals(DirectoryExecutionStatus.UNKNOWN, result.execution?.status)
        assertFalse(events.any { it.eventType == EventType.EXECUTION_COMPLETED })
        val contradictoryUnknown = events.single {
            it.eventType == EventType.EXECUTION_PHASE_CHANGED &&
                it.phase == EventPhase.UNKNOWN && it.outcome == EventOutcome.UNKNOWN
        }
        assertEquals(
            DispatchState.REJECTED,
            (contradictoryUnknown.payload as ExecutionAttributes).dispatchState
        )

        val reconciled = coordinatorAcceptAfterUnknown(result.executionId, events)
        assertEquals(DirectoryExecutionStatus.SUCCEEDED, reconciled.status)
        assertTrue(events.any { it.eventType == EventType.EXECUTION_COMPLETED && it.outcome == EventOutcome.SUCCESS })
    }

    private fun coordinatorAcceptAfterUnknown(id: ExecutionId, events: MutableList<AtlasEvent>): DirectoryExecution {
        val repo = InMemoryDirectoryExecutionRepository()
        repo.insertIfAbsent(DirectoryExecution(id, status = DirectoryExecutionStatus.UNKNOWN))
        val subject = AsyncCreateDirectoryCoordinator(
            CreateDirectoryValidator(),
            AsyncDirectoryCreationPort { _, _ -> DirectoryDispatchReceipt.Accepted },
            repo,
            Ids(),
            ExecutionEventObserver { events += it }
        )
        return checkNotNull(subject.accept(DirectoryExecutionEvent.CompletionVerified(id, location)))
    }

    @Test fun timeoutUnknownTransitionIsObservableWithoutPersistence() {
        val id = ExecutionId(UUID.randomUUID().toString())
        val repository = InMemoryDirectoryExecutionRepository()
        repository.insertIfAbsent(DirectoryExecution(id))
        val events = mutableListOf<AtlasEvent>()

        TermuxCreateDirectoryAdapter.markUnknown(
            repository, id, "P2_SECRET_TIMEOUT_REASON",
            ExecutionEventObserver { events += it }, DispatchState.TIMED_OUT
        )

        assertEquals(DirectoryExecutionStatus.UNKNOWN, repository.get(id)?.status)
        val timeoutUnknown = events.single {
            it.phase == EventPhase.UNKNOWN && it.outcome == EventOutcome.UNKNOWN &&
                it.source == ComponentCode.TERMUX_ADAPTER
        }
        assertEquals(
            DispatchState.TIMED_OUT,
            (timeoutUnknown.payload as ExecutionAttributes).dispatchState
        )
        assertFalse(events.joinToString().contains("P2_SECRET_TIMEOUT_REASON"))
    }

    @Test fun observerFailureCannotChangeExecutionAndP2P3ValuesNeverEnterEvents() {
        val throwingObserver = ExecutionEventObserver { throw IllegalStateException("P3_OBSERVER_SENTINEL") }
        val result = coordinator(throwingObserver, AsyncDirectoryCreationPort { request, sink ->
            sink.emit(DirectoryExecutionEvent.CompletionVerified(request.executionId, location))
            DirectoryDispatchReceipt.Accepted
        }).submit(input())

        assertEquals(DirectoryExecutionStatus.SUCCEEDED, result.execution?.status)

        val recorded = mutableListOf<AtlasEvent>()
        coordinator(ExecutionEventObserver { recorded += it }, AsyncDirectoryCreationPort { _, _ ->
            DirectoryDispatchReceipt.Accepted
        }).submit(input())
        val serialized = recorded.joinToString()
        assertFalse(serialized.contains("P2_SECRET_DIRECTORY_NAME"))
        assertFalse(serialized.contains("P3_SECRET_PARENT_REFERENCE"))
        assertTrue(recorded.all { it.recordingClass == RecordingClass.P1 })
        assertTrue(recorded.all { it.payload is ExecutionAttributes })
        assertTrue(recorded.all { AtlasEventValidator.validate(it) == EventValidationResult.Valid })
    }
}
