package org.atlas.prototype

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import java.util.UUID
import org.atlas.prototype.presentation.createdirectory.CreateDirectoryDemoFactory
import org.atlas.prototype.domain.files.CreateDirectoryInput
import org.atlas.prototype.domain.files.ParentLocationRef
import org.atlas.prototype.domain.files.LocationKind
import org.atlas.prototype.domain.files.ContextProvenance
import org.atlas.prototype.domain.files.ExecutionId
import org.atlas.prototype.infrastructure.termux.TermuxCreateDirectoryAdapter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

// Privacy-hardening branch: copied diagnostics contain stage IDs and timestamps only.\nclass MainActivity : ComponentActivity() {
    private var output by mutableStateOf("Experiment 5: callback plus recoverable result files.")
    private var running by mutableStateOf(false)
    private var selectedFolder by mutableStateOf("No result folder selected")
    private var demoDirectoryName by mutableStateOf("AtlasDemo")
    private var demoActionResult by mutableStateOf("Fake adapter only — no real folder will be created.")
    private var g2FixtureSelected by mutableStateOf(false)
    private var realDirectoryName by mutableStateOf("atlas-g2-createdirectory-smoke")
    private var realExecutionId by mutableStateOf<String?>(null)
    private var realActionRunning by mutableStateOf(false)
    private var realActionResult by mutableStateOf("The real Termux adapter has not been run.")
    private val createDirectoryPresenter by lazy { CreateDirectoryDemoFactory.createPresenter() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingTimeout: Runnable? = null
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
            AtlasLogger.log("result_files", "SAF folder selected; uri=$uri; candidatePath=${directory.filesystemPath}")
        } catch (e: Exception) {
            output = "Folder not accepted: ${e.message ?: e.javaClass.simpleName}"
            AtlasLogger.log("result_files", "SAF folder selection rejected: ${e.message}")
        }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        AtlasLogger.initialize(applicationContext)
        AtlasLogger.log("lifecycle", "MainActivity created; sdk=${Build.VERSION.SDK_INT}; targetSdk=${applicationInfo.targetSdkVersion}")
        TermuxResultFiles.selectedDirectory(this)?.let { selectedFolder = it.filesystemPath }
        realExecutionId = prefs.getString("g2_latest_execution_id", null)

        folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> handleFolderSelection(uri) }

        PrototypeResultStore.onResult = { result ->
            runOnUiThread {
                cancelPendingTimeout()
                output = result
                running = false
                AtlasLogger.log("ui", "Callback result displayed; textLength=${result.length}")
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
                                    demoActionResult = "Status: ${result.status}\\nAction: ${result.actionType.value} v${result.actionVersion.value}\\nExecution: ${result.executionId.value}\\nSummary: ${result.summary}" +
                                        (result.error?.let { "\\nError: ${it.category} / ${it.source}: ${it.userMessage}" } ?: "") +
                                        (result.createdLocation?.let { "\\nCreated reference (FAKE): ${it.referenceId}" } ?: "")
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Run CreateDirectory (Fake)") }
                            Text(demoActionResult, style = MaterialTheme.typography.bodySmall)
                            Text("G2 · CreateDirectory (real Termux adapter)", style = MaterialTheme.typography.titleMedium)
                            Text("Disposable parent: ${TermuxCreateDirectoryAdapter.FIXTURE_PARENT_PATH}", style = MaterialTheme.typography.bodySmall)
                            Text("Create this empty parent manually in Termux first. Atlas will not create or clean up the parent.", style = MaterialTheme.typography.bodySmall)
                            Text(
                                if (g2FixtureSelected) "Parent context explicitly selected."
                                else "Parent context not selected. Select it before running.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = { g2FixtureSelected = true },
                                enabled = !g2FixtureSelected,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (g2FixtureSelected) "G2 fixture selected" else "Select approved G2 fixture") }
                            OutlinedTextField(
                                value = realDirectoryName,
                                onValueChange = { realDirectoryName = it },
                                label = { Text("Real directory name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = { runRealCreateDirectory() },
                                enabled = g2FixtureSelected && selectedFolder != "No result folder selected" && !realActionRunning,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (realActionRunning) "Submitting…" else "Run CreateDirectory (Termux)") }
                            Button(
                                onClick = { refreshRealCreateDirectory() },
                                enabled = realExecutionId != null && !realActionRunning,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Refresh real execution status") }
                            Text(realActionResult, style = MaterialTheme.typography.bodySmall)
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
                            Button(onClick = { testSimulatedAndroidRejection() }, modifier = Modifier.fillMaxWidth()) {
                                Text("Test simulated Android rejection")
                            }
                            Button(onClick = { runStdinTest() }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
                                Text("Test stdin input")
                            }
                            Button(onClick = { copyDebugLog() }, modifier = Modifier.fillMaxWidth()) { Text("Copy privacy-safe diagnostics") }
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 112.dp, max = 190.dp),
                            tonalElevation = 2.dp,
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text("Experiment output", style = MaterialTheme.typography.titleMedium)
                                Text(output, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AtlasLogger.log("lifecycle", "MainActivity resumed; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}")
        recoverLatestResult(silent = true)
        if (realExecutionId != null) refreshRealCreateDirectory()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        AtlasLogger.log("lifecycle", "MainActivity window focus changed; hasFocus=$hasFocus")
    }

    override fun onUserLeaveHint() { AtlasLogger.log("lifecycle", "MainActivity user-leave hint"); super.onUserLeaveHint() }
    override fun onPause() { AtlasLogger.log("lifecycle", "MainActivity paused"); super.onPause() }
    override fun onStop() { AtlasLogger.log("lifecycle", "MainActivity stopped"); super.onStop() }
    override fun onDestroy() {
        cancelPendingTimeout()
        AtlasLogger.log("lifecycle", "MainActivity destroyed; changingConfigurations=$isChangingConfigurations")
        super.onDestroy()
    }


    private fun runRealCreateDirectory() {
        if (!g2FixtureSelected) {
            realActionResult = "Select the approved G2 fixture parent first."
            return
        }
        if (selectedFolder == "No result folder selected") {
            realActionResult = "Choose Documents/AtlasResults first; the adapter needs the existing SAF result channel."
            return
        }
        val directoryName = realDirectoryName
        realActionRunning = true
        realActionResult = "Submitting CreateDirectory to the durable execution coordinator…"
        val app = application as AtlasPrototypeApplication
        app.executeDatabaseTask {
            try {
                val submission = app.asyncCreateDirectoryPresenter.submit(
                    CreateDirectoryInput(
                        parent = ParentLocationRef(
                            TermuxCreateDirectoryAdapter.FIXTURE_REFERENCE_ID,
                            LocationKind.TERMUX_PATH,
                            ContextProvenance.EXPLICIT_SELECTION
                        ),
                        directoryName = directoryName
                    )
                )
                runOnUiThread {
                    realActionRunning = false
                    realExecutionId = submission.executionId.value
                    prefs.edit().putString("g2_latest_execution_id", submission.executionId.value).apply()
                    val execution = submission.execution
                    realActionResult = if (execution == null) {
                        "Execution record could not be persisted.\nExecution: ${submission.executionId.value}"
                    } else {
                        buildString {
                            append("Execution: ").append(execution.executionId.value)
                            append("\nStatus: ").append(execution.status)
                            execution.error?.let { append("\nError: ").append(it.category).append(" — ").append(it.userMessage) }
                        }
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    realActionRunning = false
                    realActionResult = "Submission failed: ${error.javaClass.simpleName}: ${error.message ?: "no details"}"
                }
            }
        }
    }

    private fun refreshRealCreateDirectory() {
        val rawId = realExecutionId ?: return
        realActionRunning = true
        val app = application as AtlasPrototypeApplication
        app.executeDatabaseTask {
            val execution = app.asyncCreateDirectoryPresenter.execution(ExecutionId(rawId))
            runOnUiThread {
                realActionRunning = false
                realActionResult = if (execution == null) {
                    "No durable execution record found for $rawId."
                } else {
                    buildString {
                        append("Execution: ").append(execution.executionId.value)
                        append("\\nStatus: ").append(execution.status)
                        execution.createdLocation?.let { append("\\nCreated reference: ").append(it.referenceId) }
                        execution.error?.let { append("\\nError: ").append(it.category).append(" — ").append(it.userMessage) }
                    }
                }
            }
        }
    }

    private fun recoverLatestResult(silent: Boolean = false) {
        val id = prefs.getString("latest_execution_id", null) ?: return
        try {
            val recovered = TermuxResultFiles.readCompleted(this, id)
            if (recovered != null) {
                output = recovered
                running = false
                cancelPendingTimeout()
                AtlasLogger.log("result_files", "Recovered completed execution from SAF; executionId=$id")
            } else if (!silent) {
                output = "No completed result files found yet for execution $id. Check Termux storage permission and wait for the command to finish."
            }
        } catch (e: Exception) {
            if (!silent) output = "Could not read result files: ${e.message ?: e.javaClass.simpleName}"
            AtlasLogger.log("result_files", "Recovery failed; executionId=$id; error=${e.message}")
        }
    }

    private fun cancelPendingTimeout() { pendingTimeout?.let(mainHandler::removeCallbacks); pendingTimeout = null }

    private fun copyDebugLog() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Atlas debug log", AtlasLogger.readAll()))
        Toast.makeText(this, "Privacy-safe diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
        AtlasLogger.log("diagnostics", "User copied debug log to clipboard")
    }

    private fun runStdinTest() = runTestCommand(background = true, useStdin = true)

    private fun testMissingRunCommandService() {
        cancelPendingTimeout(); running = false
        val intent = Intent("com.termux.RUN_COMMAND").setClassName("com.termux", "com.termux.app.AtlasMissingRunCommandService")
        val resolved = resolveServiceCompat(intent)
        AtlasLogger.log("integration_check", "Simulated missing RUN_COMMAND service; resolved=${resolved != null}; no command dispatched")
        output = if (resolved == null) "Integration unavailable (simulated): Termux RUN_COMMAND service could not be resolved. No command was sent." else "Unexpected test result: simulated service unexpectedly resolved. No command was sent."
    }

    private fun testSimulatedAndroidRejection() {
        cancelPendingTimeout(); running = false
        output = "Simulated dispatch rejection. No Intent was sent and no Termux command was executed; this does not prove Android rejected a real request."
        AtlasLogger.log("dispatch_rejection_simulated", "Synthetic SecurityException classification test; no Android service call attempted")
    }

    private fun runTestCommand(background: Boolean, useStdin: Boolean = false, expectedFailure: Boolean = false) {
        val directory = TermuxResultFiles.selectedDirectory(this)
        if (directory == null) {
            output = "Choose Documents/AtlasResults first. The result-file recovery path is not configured."
            return
        }
        if (packageManager.getPackageInfoCompat("com.termux") == null) {
            output = "Termux was not found. Install Termux and try again."
            return
        }
        cancelPendingTimeout()
        running = true
        val executionId = UUID.randomUUID().toString()
        prefs.edit().putString("latest_execution_id", executionId).apply()
        val resultDirectory = try { TermuxResultFiles.createExecutionDirectory(this, executionId) } catch (e: Exception) {
            running = false
            output = "Could not prepare result folder: ${e.message ?: e.javaClass.simpleName}"
            AtlasLogger.log("result_files", "Could not create execution directory; executionId=$executionId; error=${e.message}")
            return
        }
        val callbackIntent = Intent(this, TermuxResultReceiver::class.java)
            .setAction("org.atlas.prototype.TERMUX_RESULT")
            .setData(Uri.parse("atlas-prototype://termux-callback/$executionId"))
            .putExtra("org.atlas.prototype.EXTRA_EXECUTION_ID", executionId)
        val flags = PendingIntent.FLAG_ONE_SHOT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(this, executionId.hashCode(), callbackIntent, flags)

        val commandPath = when {
            useStdin -> "/data/data/com.termux/files/usr/bin/cat"
            expectedFailure || !background -> "/data/data/com.termux/files/usr/bin/sh"
            else -> "/data/data/com.termux/files/usr/bin/printf"
        }
        val args = when {
            useStdin -> emptyArray<String>()
            expectedFailure -> arrayOf("-c", "echo Atlas_expected_failure >&2; exit 23")
            !background -> arrayOf("-c", "sleep 12; echo Atlas_foreground_session_OK")
            else -> arrayOf("Atlas OK\\n")
        }
        PrototypeResultStore.requestStartedAtMs = SystemClock.elapsedRealtime()
        val command = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", commandPath)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
            putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            putExtra("com.termux.RUN_COMMAND_RESULT_DIRECTORY", resultDirectory)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Atlas result recovery test")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Writes a uniquely identified result record for Atlas recovery testing.")
            if (useStdin) putExtra("com.termux.RUN_COMMAND_STDIN", "Atlas stdin OK\\n")
            if (!background) putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
        }

        if (resolveServiceCompat(command) == null) {
            running = false; output = "Termux RUN_COMMAND service unavailable. No command sent."; return
        }
        if (checkSelfPermission("com.termux.permission.RUN_COMMAND") != PackageManager.PERMISSION_GRANTED) {
            running = false; output = "Atlas lacks com.termux.permission.RUN_COMMAND. No command sent."; return
        }
        output = "Sending command. Result files will be written to: $resultDirectory"
        AtlasLogger.log("command", "Dispatching; executionId=$executionId; resultDirectory=$resultDirectory; background=$background")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(command) else startService(command)
            val timeout = Runnable {
                if (running) {
                    running = false
                    recoverLatestResult(silent = false)
                    if (running.not() && output.startsWith("Sending command")) output = "No callback or result file received within 30 seconds. Outcome remains UNKNOWN."
                    AtlasLogger.log("timeout", "No callback within 30s; executionId=$executionId; outcome=UNKNOWN")
                }
                pendingTimeout = null
            }
            pendingTimeout = timeout
            mainHandler.postDelayed(timeout, 30_000L)
        } catch (e: Exception) {
            running = false
            output = "Dispatch failed (${e.javaClass.simpleName}): ${e.message ?: "no details"}"
            AtlasLogger.log("dispatch_error", "${e.javaClass.simpleName}: ${e.message}")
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
