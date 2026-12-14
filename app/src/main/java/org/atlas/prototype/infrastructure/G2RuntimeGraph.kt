package org.atlas.prototype.infrastructure

import android.content.Context
import androidx.room.Room
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import org.atlas.prototype.domain.files.ConflictPolicy
import org.atlas.prototype.domain.files.ContextProvenance
import org.atlas.prototype.domain.files.CreateDirectoryInput
import org.atlas.prototype.domain.files.CreateDirectoryValidator
import org.atlas.prototype.domain.files.DirectoryCreationRequest
import org.atlas.prototype.domain.files.DirectoryExecution
import org.atlas.prototype.domain.files.DirectoryExecutionEvent
import org.atlas.prototype.domain.files.DirectoryExecutionRequestSnapshot
import org.atlas.prototype.domain.files.ExecutionId
import org.atlas.prototype.domain.files.LocationKind
import org.atlas.prototype.domain.files.ParentLocationRef
import org.atlas.prototype.infrastructure.persistence.AtlasG2ExecutionDatabase
import org.atlas.prototype.infrastructure.persistence.G2StartupRecoveryCoordinator
import org.atlas.prototype.infrastructure.persistence.RoomG2DirectoryExecutionRepository
import org.atlas.prototype.infrastructure.termux.AndroidG2ResultPendingIntentFactory
import org.atlas.prototype.infrastructure.termux.G2AndroidCallbackDispatcher
import org.atlas.prototype.infrastructure.termux.G2AndroidCallbackReceiverRegistry
import org.atlas.prototype.infrastructure.termux.G2AndroidPhaseTimeoutController
import org.atlas.prototype.infrastructure.termux.G2AndroidRunCommandTransport
import org.atlas.prototype.infrastructure.termux.G2RegisteredResultDirectoryResolver
import org.atlas.prototype.infrastructure.termux.G2ResultDirectoryAccess
import org.atlas.prototype.infrastructure.termux.G2ResultDirectoryAllocator
import org.atlas.prototype.infrastructure.termux.G2SafResultDirectoryAccess
import org.atlas.prototype.infrastructure.termux.G2TermuxCallbackEnvelope
import org.atlas.prototype.infrastructure.termux.G2TermuxCallbackReceiver
import org.atlas.prototype.infrastructure.termux.G2TermuxCreateDirectoryAdapter
import org.atlas.prototype.infrastructure.termux.G2TermuxResultParser
import org.atlas.prototype.infrastructure.termux.G2TermuxResultManifest
import org.atlas.prototype.infrastructure.termux.G2TermuxTransportPreparation
import org.atlas.prototype.infrastructure.termux.G2TermuxTransportReceipt
import org.atlas.prototype.infrastructure.termux.G2TermuxCommandTransport
import org.atlas.prototype.infrastructure.termux.G2TermuxProtocol
import org.atlas.prototype.domain.files.DirectoryExecutionEventSink
import org.atlas.prototype.domain.files.DirectoryExecutionReducer

internal data class G2RuntimeResultDirectories(
    val allocator: G2ResultDirectoryAllocator,
    val access: G2ResultDirectoryAccess
)

enum class G2RuntimePhase { STARTING, READY, FAILED, CLOSED }

enum class G2ParentPreflightPhase { IDLE, PREPARING, DISPATCHED, READY, FAILED, UNKNOWN, BLOCKED }

data class G2ParentPreflightStatus(
    val phase: G2ParentPreflightPhase = G2ParentPreflightPhase.IDLE,
    val executionId: String? = null,
    val targetPath: String? = null,
    val resultDirectoryId: String? = null,
    val detail: String? = null,
    val parentPreflightDispatches: Int = 0,
    val createDispatches: Int = 0,
    val verifyDispatches: Int = 0
) {
    val displayText: String
        get() = buildString {
            append("G2 one-phase parent preflight: ").append(phase.name)
            executionId?.let { append("\nExecution: ").append(it) }
            targetPath?.let { append("\nRead-only target probe: ").append(it) }
            resultDirectoryId?.let { append("\nSAF result directory: ").append(it) }
            append("\nRUN_COMMAND dispatches — PARENT_PREFLIGHT: ").append(parentPreflightDispatches)
            append(", CREATE: ").append(createDispatches)
            append(", VERIFY: ").append(verifyDispatches)
            detail?.let { append("\n").append(it) }
            if (phase == G2ParentPreflightPhase.READY) {
                append("\nParent preflight passed. CREATE was intentionally not dispatched; the full CreateDirectory execution remains UNKNOWN/incomplete.")
            }
        }
}

data class G2RuntimeStatus(
    val phase: G2RuntimePhase,
    val recovery: G2StartupRecoveryCoordinator.Report? = null,
    val errorType: String? = null
) {
    val displayText: String
        get() = when (phase) {
            G2RuntimePhase.STARTING -> "G2 runtime: starting isolated recovery; G2 dispatch is disabled."
            G2RuntimePhase.READY ->
                "G2 runtime: G2-only recovery ready (inspected=${recovery?.inspected ?: 0}, " +
                    "unknown=${recovery?.markedUnknown ?: 0}); only the explicit one-phase parent preflight is available; CREATE/VERIFY advancement remains disabled."
            G2RuntimePhase.FAILED ->
                "G2 runtime BLOCKED: isolated initialization/recovery failed (${errorType ?: "unknown"}); G2 dispatch remains disabled."
            G2RuntimePhase.CLOSED -> "G2 runtime: closed."
        }
}

/**
 * Application-scoped G2 composition root.
 *
 * It opens only atlas-g2-executions.db, completes G2 startup recovery before publishing
 * the Android callback dispatcher, and shares one process-local timeout controller between
 * the adapter and callback receiver. C2-E permits only the explicitly requested PARENT_PREFLIGHT
 * phase; callback-driven CREATE/VERIFY advancement remains hard-disabled.
 */
class G2RuntimeGraph internal constructor(
    context: Context,
    private val databaseFactory: (Context) -> AtlasG2ExecutionDatabase = { appContext ->
        Room.databaseBuilder(
            appContext,
            AtlasG2ExecutionDatabase::class.java,
            AtlasG2ExecutionDatabase.DATABASE_NAME
        ).addMigrations(AtlasG2ExecutionDatabase.MIGRATION_1_2).build()
    },
    private val resultDirectoriesFactory: (Context) -> G2RuntimeResultDirectories = { appContext ->
        val saf = G2SafResultDirectoryAccess(appContext)
        G2RuntimeResultDirectories(saf, saf)
    },
    private val transportFactory: (Context) -> G2TermuxCommandTransport = { appContext ->
        G2AndroidRunCommandTransport(appContext, AndroidG2ResultPendingIntentFactory(appContext))
    },
    private val timeoutControllerFactory: () -> G2AndroidPhaseTimeoutController = {
        G2AndroidPhaseTimeoutController()
    }
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "atlas-g2-runtime").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArrayList<(G2RuntimeStatus) -> Unit>()
    private val preflightListeners = CopyOnWriteArrayList<(G2ParentPreflightStatus) -> Unit>()
    private val preflightStarted = AtomicBoolean(false)
    private val transportCounts = G2CountingTermuxCommandTransport()
    @Volatile private var preflightStatus = G2ParentPreflightStatus()
    @Volatile private var g2Store: RoomG2DirectoryExecutionRepository? = null
    @Volatile private var g2Adapter: G2TermuxCreateDirectoryAdapter? = null
    @Volatile private var g2EventSink: DirectoryExecutionEventSink? = null
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var currentStatus = G2RuntimeStatus(G2RuntimePhase.STARTING)

    @Volatile
    private var database: AtlasG2ExecutionDatabase? = null

    @Volatile
    private var timeoutController: G2AndroidPhaseTimeoutController? = null

    val status: G2RuntimeStatus
        get() = currentStatus

    fun observe(listener: (G2RuntimeStatus) -> Unit): AutoCloseable {
        listeners += listener
        runCatching { listener(currentStatus) }
        return AutoCloseable { listeners -= listener }
    }

    fun observeParentPreflight(listener: (G2ParentPreflightStatus) -> Unit): AutoCloseable {
        preflightListeners += listener
        runCatching { listener(preflightStatus) }
        return AutoCloseable { preflightListeners -= listener }
    }

    val parentPreflightStatus: G2ParentPreflightStatus
        get() = preflightStatus

    /**
     * Starts one explicitly requested, one-phase fixture probe. It dispatches only PARENT_PREFLIGHT;
     * callback continuation remains hard-disabled, so CREATE and VERIFY cannot be reached.
     * Call from a background thread because Room persistence and transport preparation are synchronous.
     */
    @Synchronized
    fun runParentPreflightOnly(): G2ParentPreflightStatus {
        if (currentStatus.phase != G2RuntimePhase.READY) {
            return publishPreflight(preflightStatus.copy(
                phase = G2ParentPreflightPhase.BLOCKED,
                detail = "G2 runtime is not READY; no RUN_COMMAND was attempted."
            ))
        }
        if (!preflightStarted.compareAndSet(false, true)) return preflightStatus

        val store = g2Store ?: return publishPreflight(preflightStatus.copy(
            phase = G2ParentPreflightPhase.BLOCKED,
            detail = "G2 execution store is unavailable; no RUN_COMMAND was attempted."
        ))
        val adapter = g2Adapter ?: return publishPreflight(preflightStatus.copy(
            phase = G2ParentPreflightPhase.BLOCKED,
            detail = "G2 adapter is unavailable; no RUN_COMMAND was attempted."
        ))
        val sink = g2EventSink ?: return publishPreflight(preflightStatus.copy(
            phase = G2ParentPreflightPhase.BLOCKED,
            detail = "G2 event sink is unavailable; no RUN_COMMAND was attempted."
        ))

        val id = UUID.randomUUID().toString()
        val directoryName = "atlas-g2-preflight-${id.take(8)}"
        val parent = ParentLocationRef(
            G2TermuxProtocol.FIXTURE_REFERENCE_ID,
            LocationKind.TERMUX_PATH,
            ContextProvenance.EXPLICIT_SELECTION
        )
        val input = CreateDirectoryInput(parent, directoryName, ConflictPolicy.CREATE_ONLY)
        if (!CreateDirectoryValidator().validate(input).isValid) {
            return publishPreflight(preflightStatus.copy(
                phase = G2ParentPreflightPhase.FAILED,
                executionId = id,
                detail = "The generated fixture probe input failed validation; no RUN_COMMAND was attempted."
            ))
        }

        val executionId = ExecutionId(id)
        val execution = DirectoryExecution(
            executionId = executionId,
            request = DirectoryExecutionRequestSnapshot(
                parent.referenceId, parent.kind, parent.provenance, directoryName, ConflictPolicy.CREATE_ONLY
            )
        )
        if (!store.insertIfAbsent(execution)) {
            return publishPreflight(preflightStatus.copy(
                phase = G2ParentPreflightPhase.FAILED,
                executionId = id,
                detail = "The isolated G2 execution record could not be persisted; no RUN_COMMAND was attempted."
            ))
        }

        transportCounts.reset()
        publishPreflight(G2ParentPreflightStatus(
            phase = G2ParentPreflightPhase.PREPARING,
            executionId = id,
            targetPath = G2TermuxProtocol.FIXTURE_PARENT_PATH + "/" + directoryName
        ))
        val request = DirectoryCreationRequest(executionId, parent, directoryName, ConflictPolicy.CREATE_ONLY)
        return when (val receipt = adapter.dispatch(request, sink)) {
            org.atlas.prototype.domain.files.DirectoryDispatchReceipt.Accepted -> {
                sink.emit(DirectoryExecutionEvent.DispatchAccepted(executionId))
                if (preflightStatus.phase == G2ParentPreflightPhase.PREPARING) {
                    publishPreflight(preflightStatus.copy(
                        phase = G2ParentPreflightPhase.DISPATCHED,
                        parentPreflightDispatches = transportCounts.parent.get(),
                        createDispatches = transportCounts.create.get(),
                        verifyDispatches = transportCounts.verify.get(),
                        detail = "The initial phase was accepted by the transport boundary; awaiting its correlated callback."
                    ))
                } else {
                    publishPreflight(preflightStatus.copy(
                        parentPreflightDispatches = transportCounts.parent.get(),
                        createDispatches = transportCounts.create.get(),
                        verifyDispatches = transportCounts.verify.get()
                    ))
                }
            }
            is org.atlas.prototype.domain.files.DirectoryDispatchReceipt.Rejected -> {
                sink.emit(DirectoryExecutionEvent.DispatchRejected(executionId, receipt.reason))
                publishPreflight(preflightStatus.copy(
                    phase = G2ParentPreflightPhase.FAILED,
                    parentPreflightDispatches = transportCounts.parent.get(),
                    createDispatches = transportCounts.create.get(),
                    verifyDispatches = transportCounts.verify.get(),
                    detail = receipt.reason ?: "The initial phase was rejected before dispatch."
                ))
            }
        }
    }

    private fun publishPreflight(next: G2ParentPreflightStatus): G2ParentPreflightStatus {
        preflightStatus = next
        preflightListeners.forEach { listener -> runCatching { listener(next) } }
        return next
    }

    fun start() {
        if (!started.compareAndSet(false, true) || closed.get()) return
        // Never allow a dispatcher from a previous Application/test instance to survive startup.
        G2AndroidCallbackReceiverRegistry.dispatcherFactory = null
        publish(G2RuntimeStatus(G2RuntimePhase.STARTING))
        executor.execute { initialize() }
    }

    private fun initialize() {
        try {
            val g2Database = databaseFactory(appContext)
            database = g2Database
            val store = RoomG2DirectoryExecutionRepository(g2Database)
            val directories = resultDirectoriesFactory(appContext)
            val resolver = G2RegisteredResultDirectoryResolver(store, directories.access)
            val recovery = G2StartupRecoveryCoordinator(
                store,
                resolver,
                G2TermuxResultParser()
            ).recover()

            if (closed.get()) {
                g2Database.close()
                database = null
                return
            }

            val timeout = timeoutControllerFactory()
            timeoutController = timeout
            val delegateTransport = transportFactory(appContext)
            val transport = CountingTransport(delegateTransport, transportCounts)
            val adapter = G2TermuxCreateDirectoryAdapter(
                store = store,
                resultDirectories = directories.allocator,
                transport = transport,
                timeoutScheduler = timeout
            )

            val eventSink = DirectoryExecutionEventSink { event ->
                val current = store.get(event.executionId) ?: return@DirectoryExecutionEventSink
                val next = DirectoryExecutionReducer.apply(current, event)
                if (next != current && !store.update(next)) {
                    throw IllegalStateException("G2 execution state could not be persisted.")
                }
                if (preflightStatus.executionId == event.executionId.value &&
                    event is DirectoryExecutionEvent.OutcomeUncertain &&
                    preflightStatus.phase !in setOf(G2ParentPreflightPhase.READY, G2ParentPreflightPhase.FAILED)
                ) {
                    publishPreflight(preflightStatus.copy(
                        phase = G2ParentPreflightPhase.UNKNOWN,
                        parentPreflightDispatches = transportCounts.parent.get(),
                        createDispatches = transportCounts.create.get(),
                        verifyDispatches = transportCounts.verify.get(),
                        detail = event.reason ?: "The callback outcome is uncertain; no retry will be attempted."
                    ))
                }
            }
            g2Store = store
            g2Adapter = adapter
            g2EventSink = eventSink

            // C2-E permits the explicit parent-preflight entrypoint; callback-driven phase advancement stays closed.
            val continuation = org.atlas.prototype.infrastructure.termux.G2TermuxPhaseContinuation { id, phase, sink ->
                if (PHASE_ADVANCEMENT_ENABLED) adapter.dispatchNext(id, phase, sink) else false
            }
            val callbackReceiver = G2TermuxCallbackReceiver(
                store = store,
                resolver = resolver,
                parser = G2TermuxResultParser(),
                timeoutController = timeout,
                continuation = continuation,
                eventSink = eventSink,
                onParentPreflightResult = { manifest ->
                    if (preflightStatus.executionId == manifest.executionId) {
                        val passed = manifest.status == "PARENT_READY" && manifest.exitCode == 0
                        publishPreflight(preflightStatus.copy(
                            phase = if (passed) G2ParentPreflightPhase.READY else G2ParentPreflightPhase.FAILED,
                            resultDirectoryId = manifest.resultDirectoryId,
                            parentPreflightDispatches = transportCounts.parent.get(),
                            createDispatches = transportCounts.create.get(),
                            verifyDispatches = transportCounts.verify.get(),
                            detail = "Correlated result: ${manifest.status} (exit=${manifest.exitCode}); target was checked but not created."
                        ))
                    }
                }
            )
            val dispatcher = G2AndroidCallbackDispatcher { callback ->
                callbackReceiver.receive(callback)
            }

            if (closed.get()) {
                timeout.close()
                g2Database.close()
                return
            }

            // Publish only after recovery has completed and the complete G2 graph exists.
            G2AndroidCallbackReceiverRegistry.dispatcherFactory = { dispatcher }
            publish(G2RuntimeStatus(G2RuntimePhase.READY, recovery = recovery))
        } catch (error: Exception) {
            G2AndroidCallbackReceiverRegistry.dispatcherFactory = null
            timeoutController?.close()
            timeoutController = null
            database?.close()
            database = null
            publish(G2RuntimeStatus(
                G2RuntimePhase.FAILED,
                errorType = error.javaClass.simpleName
            ))
        }
    }

    private fun publish(next: G2RuntimeStatus) {
        currentStatus = next
        listeners.forEach { listener -> runCatching { listener(next) } }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        G2AndroidCallbackReceiverRegistry.dispatcherFactory = null
        timeoutController?.close()
        timeoutController = null
        database?.close()
        database = null
        g2Store = null
        g2Adapter = null
        g2EventSink = null
        executor.shutdownNow()
        publish(G2RuntimeStatus(G2RuntimePhase.CLOSED))
    }

    private companion object {
        // A later separately approved gate may enable phase advancement after device preconditions.
        const val PHASE_ADVANCEMENT_ENABLED = false
    }
}
private class G2CountingTermuxCommandTransport {
    val parent = AtomicInteger(0)
    val create = AtomicInteger(0)
    val verify = AtomicInteger(0)

    fun reset() {
        parent.set(0)
        create.set(0)
        verify.set(0)
    }
}

private class CountingTransport(
    private val delegate: G2TermuxCommandTransport,
    private val counts: G2CountingTermuxCommandTransport
) : G2TermuxCommandTransport {
    override fun prepare(command: org.atlas.prototype.infrastructure.termux.G2TermuxCommand): G2TermuxTransportPreparation =
        delegate.prepare(command)

    override fun dispatch(command: org.atlas.prototype.infrastructure.termux.G2TermuxCommand): G2TermuxTransportReceipt {
        when (command.phase) {
            G2TermuxProtocol.PARENT_PREFLIGHT -> counts.parent.incrementAndGet()
            G2TermuxProtocol.CREATE -> counts.create.incrementAndGet()
            G2TermuxProtocol.VERIFY -> counts.verify.incrementAndGet()
        }
        return delegate.dispatch(command)
    }

    override fun discardPrepared(command: org.atlas.prototype.infrastructure.termux.G2TermuxCommand) {
        delegate.discardPrepared(command)
    }
}
