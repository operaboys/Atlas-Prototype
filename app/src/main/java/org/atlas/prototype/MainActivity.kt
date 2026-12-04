package org.atlas.prototype

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.atlas.prototype.presentation.createdirectory.CreateDirectoryDemoFactory
import org.atlas.prototype.observability.producer.Experiment5Telemetry
import org.atlas.prototype.observability.producer.Experiment5ExecutionCoordinator
import org.atlas.prototype.observability.producer.Experiment5ExecutionSteps
import org.atlas.prototype.observability.producer.Experiment5ExecutionResult
import org.atlas.prototype.observability.producer.Experiment5PreflightFailure
import org.atlas.prototype.observability.producer.Experiment5DispatchResult
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

class MainActivity : ComponentActivity() {
    private val diagnosticExportScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var output by mutableStateOf("Experiment 5: callback plus recoverable result files.")
    private var running by mutableStateOf(false)
    private var selectedFolder by mutableStateOf("No result folder selected")
    private var demoDirectoryName by mutableStateOf("AtlasDemo")
    private var demoActionResult by mutableStateOf("Fake adapter only — no real folder will be created.")
    private var showFullOutput by mutableStateOf(false)
    private val createDirectoryPresenter by lazy { CreateDirectoryDemoFactory.createPresenter() }
    private val prefs by lazy { getSharedPreferences("termux_result_files", MODE_PRIVATE) }

    private lateinit var folderPicker: ActivityResultLauncher<Uri?>

    private fun handleFolderSelection(uri: Uri?) {
        if (uri == null) {
            output = "Folder selection cancelled."
            return
        }
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            val directory = TermuxResultFiles.persistSelection(this, uri, flags)
            selectedFolder = directory.filesystemPath
            output = "Result folder selected. Next, run a test and verify Termux can write there."
            // Selected URI and filesystem path are intentionally excluded from diagnostics.
        } catch (e: Exception) {
            output = "Folder not accepted: ${e.message ?: e.javaClass.simpleName}"
            // Exception details remain presentation-only.
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Canonical lifecycle observations are emitted from onStart/onStop.
        TermuxResultFiles.selectedDirectory(this)?.let { selectedFolder = it.filesystemPath }

        folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> handleFolderSelection(uri) }

        PrototypeResultStore.onResult = { result ->
            runOnUiThread {
                output = result
                // A non-terminal callback must not re-enable execution while its timeout/recovery is pending.
                running = Experiment5TimeoutMonitor.pendingExecutionId() != null
                // Result text and length are not persisted as diagnostics.
            }
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("Atlas Prototype", style = MaterialTheme.typography.headlineMedium)
                            Text("G2 · CreateDirectory (Fake Adapter)", style = MaterialTheme.typography.titleMedium)
                            Text("Demo parent: not a real folder. This test does not access storage.")
                            OutlinedTextField(
                                value = demoDirectoryName,
                                onValueChange = { demoDirectoryName = it },
                                label = { Text("Directory name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    val result = createDirectoryPresenter.createDemoDirectory(demoDirectoryName)
                                    demoActionResult = "Status: ${result.status}\nAction: ${result.actionType.value} v${result.actionVersion.value}\nExecution: ${result.executionId.value}\nSummary: ${result.summary}" +
                                        (result.error?.let { "\nError: ${it.category} / ${it.source}: ${it.userMessage}" } ?: "") +
                                        (result.createdLocation?.let { "\nCreated reference (FAKE): ${it.referenceId}" } ?: "")
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Run CreateDirectory (Fake)") }
                            Text(demoActionResult, style = MaterialTheme.typography.bodySmall)
                            Text("Experiment 5 · callback + file recovery", style = MaterialTheme.typography.titleMedium)
                            Text("Result folder: $selectedFolder", style = MaterialTheme.typography.bodySmall)
                            Button(onClick = { folderPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                                Text("Choose Documents/AtlasResults")
                            }
                            Button(onClick = { runTestCommand(background = true) }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Run background test")
                            }
                            Button(onClick = { runTestCommand(background = false) }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test foreground terminal")
                            }
                            Button(onClick = { runTestCommand(background = true, expectedFailure = true) }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test expected failure (exit 23)")
                            }
                            Button(onClick = { recoverLatestResult() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Recover latest result from files")
                            }
                            Button(onClick = { testMissingRunCommandService() }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test unavailable Termux service")
                            }
                            Button(onClick = { testSimulatedAndroidRejection() }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test simulated Android rejection")
                            }
                            Button(onClick = { runStdinTest() }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test stdin input")
                            }
                            Button(onClick = { copyDebugLog() }, modifier = Modifier.fillMaxWidth()) { Text("Copy debug log") }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 112.dp, max = 190.dp),
                            tonalElevation = 2.dp,
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("Latest experiment result", style = MaterialTheme.typography.titleMedium)
                                Text(output, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                Button(onClick = { showFullOutput = true }, modifier = Modifier.fillMaxWidth()) {
                                    Text("View full output")
                                }
                            }
                        }
                        if (showFullOutput) {
                            Dialog(
                                onDismissRequest = { showFullOutput = false },
                                properties = DialogProperties(usePlatformDefaultWidth = false)
                            ) {
                                Surface(
                                    modifier = Modifier.fillMaxSize().padding(12.dp),
                                    shape = MaterialTheme.shapes.large,
                                    tonalElevation = 6.dp
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxSize().padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text("Experiment output", style = MaterialTheme.typography.titleLarge)
                                            TextButton(onClick = { showFullOutput = false }) { Text("Close") }
                                        }
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            TextButton(onClick = { copyExperimentOutput() }) { Text("Copy output") }
                                        }
                                        Surface(
                                            modifier = Modifier.weight(1f).fillMaxWidth(),
                                            tonalElevation = 1.dp,
                                            shape = MaterialTheme.shapes.medium
                                        ) {
                                            SelectionContainer {
                                                Text(output, modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        Experiment5TimeoutMonitor.attach { executionId ->
            val recovered = recoverLatestResult(silent = true)
            if (!recovered && prefs.getString("latest_execution_id", null) == executionId.toString()) {
                running = false
                if (output.startsWith("Sending command")) {
                    output = "No callback or result file received within 30 seconds. Outcome remains UNKNOWN."
                }
            }
            recovered
        }
        val observabilityRuntime = (application as? AtlasPrototypeApplication)?.observabilityRuntime
        if (observabilityRuntime != null) observabilityRuntime.foregroundObserved()
        else Experiment5Telemetry.producer.foregroundObserved()
    }

    override fun onResume() {
        super.onResume()
        val pendingExecutionId = Experiment5TimeoutMonitor.pendingExecutionId()
        if (pendingExecutionId != null) {
            // The process-scoped monitor is authoritative across Activity recreation.
            running = true
        } else if (running) {
            running = false
            if (output.startsWith("Sending command")) {
                output = "No callback or result file received within 30 seconds. Outcome remains UNKNOWN."
            }
        }
        recoverLatestResult(silent = true)
    }

    override fun onStop() {
        Experiment5TimeoutMonitor.detach()
        if (!isChangingConfigurations) {
            val observabilityRuntime = (application as? AtlasPrototypeApplication)?.observabilityRuntime
            if (observabilityRuntime != null) observabilityRuntime.backgroundObserved()
            else Experiment5Telemetry.producer.backgroundObserved()
        }
        super.onStop()
    }

    override fun onDestroy() {
        // Pending execution observation belongs to the process-scoped monitor.
        diagnosticExportScope.cancel()
        super.onDestroy()
    }

    private fun recoverLatestResult(silent: Boolean = false): Boolean {
        val id = prefs.getString("latest_execution_id", null) ?: return false
        val executionId = runCatching { UUID.fromString(id) }.getOrNull() ?: return false
        try {
            val recovered = TermuxResultFiles.inspectCompleted(this, id)
            if (recovered != null) {
                if (!silent) output = recovered.displayText
                val authoritative = recovered.inspection.authoritativeOutcome != TermuxResultOutcome.UNKNOWN
                running = if (authoritative) false else Experiment5TimeoutMonitor.pendingExecutionId() == executionId
                val app = application as? AtlasPrototypeApplication
                if (app != null) {
                    app.persistenceScope.launch {
                        app.experiment5DurableDispatchGate.resultFileRecovered(executionId, recovered.inspection)
                    }
                }
                if (authoritative) Experiment5TimeoutMonitor.cancel(executionId)
                Experiment5Telemetry.producer.resultRecovery(executionId, recovered = authoritative)
                return authoritative
            }
            if (!silent) {
                output = "No completed result files found yet for execution $id. Check Termux storage permission and wait for the command to finish."
            }
            Experiment5Telemetry.producer.resultRecovery(executionId, recovered = false)
            return false
        } catch (e: Exception) {
            Experiment5Telemetry.producer.diagnosticError(
                executionId,
                org.atlas.prototype.observability.model.ComponentCode.RECOVERY,
                e,
                org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_READ_FAILED,
                retryable = true
            )
            if (!silent) output = "Could not read result files: ${e.message ?: e.javaClass.simpleName}"
            Experiment5Telemetry.producer.resultRecovery(executionId, recovered = false)
            return false
        }
    }

    private fun copyExperimentOutput() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Atlas experiment output", output))
        Toast.makeText(this, "Experiment output copied", Toast.LENGTH_SHORT).show()
    }
    private fun copyDebugLog() {
        val runtime = (application as? AtlasPrototypeApplication)?.observabilityRuntime
        if (runtime == null) {
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Atlas debug log", "Prototype diagnostic logger unavailable."))
            Toast.makeText(this, "Diagnostic logger unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Preparing diagnostic export…", Toast.LENGTH_SHORT).show()
        diagnosticExportScope.launch {
            val export = runCatching { runtime.exportAll() }.getOrElse {
                org.atlas.prototype.observability.runtime.DiagnosticExport(false,
                    "ATLAS DIAGNOSTIC EXPORT\nexport.complete=false\nexport.reasons=export_exception")
            }
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Atlas debug log", export.text))
            val message = if (export.complete) "Complete diagnostic export copied"
                else "Incomplete diagnostic export copied — see export.reasons"
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun runStdinTest() = runTestCommand(background = true, useStdin = true)

    private fun testMissingRunCommandService() {
        val intent = Intent("com.termux.RUN_COMMAND").setClassName("com.termux", "com.termux.app.AtlasMissingRunCommandService")
        val resolved = resolveServiceCompat(intent)
        // Synthetic service check only; it is not a real execution event.
        output = if (resolved == null) "Integration unavailable (simulated): Termux RUN_COMMAND service could not be resolved. No command was sent." else "Unexpected test result: simulated service unexpectedly resolved. No command was sent."
    }

    private fun testSimulatedAndroidRejection() {
        output = "Simulated dispatch rejection. No Intent was sent and no Termux command was executed; this does not prove Android rejected a real request."
        // Synthetic rejection only; no Android service call was attempted.
    }

    internal fun hasActiveExperiment5Execution(): Boolean =
        running || Experiment5TimeoutMonitor.pendingExecutionId() != null

    private fun runTestCommand(background: Boolean, useStdin: Boolean = false, expectedFailure: Boolean = false) {
        if (hasActiveExperiment5Execution()) {
            val rejectedActionId = UUID.randomUUID()
            Experiment5Telemetry.producer.alreadyRunningRejected(rejectedActionId)
            output = "An Experiment 5 execution is still pending. Wait for its callback or timeout recovery before starting another."
            return
        }
        val app = application as? AtlasPrototypeApplication
        if (app == null) {
            output = "Durable execution storage is unavailable. No Termux command was sent."
            return
        }
        val executionId = UUID.randomUUID()
        app.executionScope.launch {
            executeTestCommand(executionId, app, background, useStdin, expectedFailure)
        }
    }

    private suspend fun executeTestCommand(
        executionId: UUID,
        app: AtlasPrototypeApplication,
        background: Boolean,
        useStdin: Boolean,
        expectedFailure: Boolean
    ) {
        var resultDirectory: String? = null
        var command: Intent? = null
        var dispatchException: Exception? = null
        val result = Experiment5ExecutionCoordinator(Experiment5Telemetry.producer).executeDurably(
            executionId,
            object : Experiment5ExecutionSteps {
                override fun resultFolderConfigured(): Boolean =
                    TermuxResultFiles.selectedDirectory(this@MainActivity) != null
                override fun termuxInstalled(): Boolean =
                    packageManager.getPackageInfoCompat("com.termux") != null
                override fun prepareResultDirectory(): Boolean {
                    running = true
                    prefs.edit().putString("latest_execution_id", executionId.toString()).apply()
                    return try {
                        resultDirectory = TermuxResultFiles.createExecutionDirectory(this@MainActivity, executionId.toString())
                        PrototypeResultStore.requestStartedAtMs = SystemClock.elapsedRealtime()
                        true
                    } catch (e: Exception) {
                        Experiment5Telemetry.producer.diagnosticError(
                            executionId,
                            org.atlas.prototype.observability.model.ComponentCode.INFRASTRUCTURE,
                            e,
                            org.atlas.prototype.observability.taxonomy.DiagnosticCode.STORAGE_WRITE_FAILED,
                            retryable = false
                        )
                        output = "Could not prepare result folder: " + (e.message ?: e.javaClass.simpleName)
                        running = false
                        false
                    }
                }
                override fun runCommandServiceAvailable(): Boolean {
                    val directoryPath = resultDirectory ?: return false
                    val callbackIntent = Intent(this@MainActivity, TermuxResultReceiver::class.java)
                        .setAction("org.atlas.prototype.TERMUX_RESULT")
                        .setData(Uri.parse("atlas-prototype://termux-callback/" + executionId))
                        .putExtra("org.atlas.prototype.EXTRA_EXECUTION_ID", executionId.toString())
                    val flags = PendingIntent.FLAG_ONE_SHOT or
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                    val callback = PendingIntent.getBroadcast(this@MainActivity, executionId.hashCode(), callbackIntent, flags)
                    val commandPath = when {
                        useStdin -> "/data/data/com.termux/files/usr/bin/cat"
                        expectedFailure || !background -> "/data/data/com.termux/files/usr/bin/sh"
                        else -> "/data/data/com.termux/files/usr/bin/printf"
                    }
                    val args = when {
                        useStdin -> emptyArray<String>()
                        expectedFailure -> arrayOf("-c", "echo Atlas_expected_failure >&2; exit 23")
                        !background -> arrayOf("-c", "sleep 12; echo Atlas_foreground_session_OK")
                        else -> arrayOf("Atlas OK\n")
                    }
                    command = Intent("com.termux.RUN_COMMAND").apply {
                        setClassName("com.termux", "com.termux.app.RunCommandService")
                        putExtra("com.termux.RUN_COMMAND_PATH", commandPath)
                        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
                        putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                        putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
                        putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
                        putExtra("com.termux.RUN_COMMAND_RESULT_DIRECTORY", directoryPath)
                        putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Atlas result recovery test")
                        putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Writes a uniquely identified result record for Atlas recovery testing.")
                        if (useStdin) putExtra("com.termux.RUN_COMMAND_STDIN", "Atlas stdin OK\n")
                        if (!background) putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
                    }
                    return resolveServiceCompat(command!!) != null
                }
                override fun runCommandPermissionGranted(): Boolean =
                    checkSelfPermission("com.termux.permission.RUN_COMMAND") == PackageManager.PERMISSION_GRANTED
                override fun dispatch(): Experiment5DispatchResult {
                    if (isFinishing || isDestroyed) return Experiment5DispatchResult.Rejected(false)
                    val intent = command ?: return Experiment5DispatchResult.Rejected(false)
                    Experiment5TimeoutMonitor.schedule(executionId, 30_000L)
                    return try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
                        else startService(intent)
                        Experiment5DispatchResult.Accepted
                    } catch (e: Exception) {
                        dispatchException = e
                        Experiment5Telemetry.producer.diagnosticError(
                            executionId,
                            org.atlas.prototype.observability.model.ComponentCode.TERMUX_IPC,
                            e,
                            if (e is SecurityException) org.atlas.prototype.observability.taxonomy.DiagnosticCode.PERMISSION_DENIED
                            else org.atlas.prototype.observability.taxonomy.DiagnosticCode.DISPATCH_REJECTED,
                            retryable = e !is SecurityException
                        )
                        Experiment5TimeoutMonitor.cancel(executionId)
                        Experiment5DispatchResult.Rejected(e is SecurityException)
                    }
                }
            },
            app.experiment5DurableDispatchGate
        )
        if (isFinishing || isDestroyed) return
        when (result) {
            Experiment5ExecutionResult.Accepted ->
                output = "Sending command. Result files will be written to: " + resultDirectory
            is Experiment5ExecutionResult.DurableBlocked -> {
                running = false
                val persistenceDetail = when (val persistence = result.persistenceResult) {
                    is org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Rejected ->
                        "rejected: ${persistence.reason.name}"
                    org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Conflict ->
                        "revision conflict"
                    org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Failed ->
                        "storage failure"
                    is org.atlas.prototype.infrastructure.persistence.Experiment5ExecutionCommitResult.Committed ->
                        "unexpected committed response"
                }
                output = "No Termux command was sent because durable execution recording failed before dispatch (${result.stage}: $persistenceDetail)."
            }
            is Experiment5ExecutionResult.InvokedButNotRecorded -> {
                running = true
                output = "Dispatch was attempted, but its final durable record failed. Treat the outcome as uncertain; do not retry this command. Wait for callback or result-file recovery."
            }
            is Experiment5ExecutionResult.Rejected -> {
                running = false
                output = when (result.failure) {
                    Experiment5PreflightFailure.RESULT_FOLDER_NOT_CONFIGURED ->
                        "Choose Documents/AtlasResults first. The result-file recovery path is not configured."
                    Experiment5PreflightFailure.TERMUX_NOT_INSTALLED ->
                        "Termux was not found. Install Termux and try again."
                    Experiment5PreflightFailure.RESULT_DIRECTORY_PREPARATION_FAILED -> output
                    Experiment5PreflightFailure.RUN_COMMAND_SERVICE_UNAVAILABLE ->
                        "Termux RUN_COMMAND service unavailable. No command sent."
                    Experiment5PreflightFailure.RUN_COMMAND_PERMISSION_DENIED ->
                        "Atlas lacks com.termux.permission.RUN_COMMAND. No command sent."
                    Experiment5PreflightFailure.DISPATCH_REJECTED,
                    Experiment5PreflightFailure.DISPATCH_SECURITY_REJECTED -> {
                        val error = dispatchException
                        "Dispatch failed (" + (error?.javaClass?.simpleName ?: "unknown") +
                            "): " + (error?.message ?: "no details")
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceCompat(intent: Intent) = if (Build.VERSION.SDK_INT >= 33)
        packageManager.resolveService(intent, PackageManager.ResolveInfoFlags.of(0)) else packageManager.resolveService(intent, 0)

    @Suppress("DEPRECATION")
    private fun PackageManager.getPackageInfoCompat(name: String) = try {
        if (Build.VERSION.SDK_INT >= 33) getPackageInfo(name, PackageManager.PackageInfoFlags.of(0)) else getPackageInfo(name, 0)
    } catch (_: PackageManager.NameNotFoundException) { null }
}
