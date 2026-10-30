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
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var output by mutableStateOf("Experiment 4: reliable result and failure diagnostics.")
    private var running by mutableStateOf(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingTimeout: Runnable? = null

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        AtlasLogger.initialize(applicationContext)
        AtlasLogger.log("lifecycle", "MainActivity created; sdk=${Build.VERSION.SDK_INT}; targetSdk=${applicationInfo.targetSdkVersion}")

        PrototypeResultStore.onResult = { result ->
            runOnUiThread {
                cancelPendingTimeout()
                output = result
                running = false
                AtlasLogger.log("ui", "Result displayed in app; textLength=${result.length}")
            }
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Atlas Prototype", style = MaterialTheme.typography.headlineMedium)
                        Text("Experiment 4 · reliable result and failure diagnostics")
                        Button(
                            onClick = { runTestCommand(background = true) },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Run background test") }
                        Button(
                            onClick = { runTestCommand(background = false) },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Test foreground terminal") }
                        Button(
                            onClick = { runTestCommand(background = true, expectedFailure = true) },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Test expected failure (exit 23)") }
                        Button(
                            onClick = { testMissingRunCommandService() },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Test unavailable Termux service") }
                        Button(
                            onClick = { testSimulatedAndroidRejection() },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Test simulated Android rejection") }
                        Button(
                            onClick = { runStdinTest() },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Test stdin input") }
                        Button(
                            onClick = { copyDebugLog() },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("Copy debug log") }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Result", style = MaterialTheme.typography.titleMedium)
                        Text(output, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AtlasLogger.log("lifecycle", "MainActivity resumed; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        AtlasLogger.log("lifecycle", "MainActivity window focus changed; hasFocus=$hasFocus; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}")
    }

    override fun onUserLeaveHint() {
        AtlasLogger.log("lifecycle", "MainActivity user-leave hint; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}")
        super.onUserLeaveHint()
    }

    override fun onPause() {
        AtlasLogger.log("lifecycle", "MainActivity paused; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}")
        super.onPause()
    }

    override fun onStop() {
        AtlasLogger.log("lifecycle", "MainActivity stopped")
        super.onStop()
    }

    override fun onDestroy() {
        cancelPendingTimeout()
        AtlasLogger.log("lifecycle", "MainActivity destroyed; changingConfigurations=$isChangingConfigurations")
        super.onDestroy()
    }

    private fun cancelPendingTimeout() {
        pendingTimeout?.let(mainHandler::removeCallbacks)
        pendingTimeout = null
    }

    private fun copyDebugLog() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Atlas debug log", AtlasLogger.readAll()))
        Toast.makeText(this, "Debug log copied to clipboard", Toast.LENGTH_SHORT).show()
        AtlasLogger.log("diagnostics", "User copied debug log to clipboard")
    }

    private fun runStdinTest() {
        runTestCommand(background = true, useStdin = true)
    }

    private fun testMissingRunCommandService() {
        cancelPendingTimeout()
        running = false
        val simulatedIntent = Intent("com.termux.RUN_COMMAND").setClassName(
            "com.termux",
            "com.termux.app.AtlasMissingRunCommandService"
        )
        val resolved = resolveServiceCompat(simulatedIntent)
        AtlasLogger.log(
            "integration_check",
            "Simulated missing RUN_COMMAND service; resolved=${resolved != null}; no command dispatched"
        )
        output = if (resolved == null) {
            "Integration unavailable (simulated): Termux RUN_COMMAND service could not be resolved. No command was sent. This is a transport/service availability failure, not a shell command failure."
        } else {
            "Unexpected test result: simulated service unexpectedly resolved. No command was sent."
        }
    }

    private fun testSimulatedAndroidRejection() {
        cancelPendingTimeout()
        running = false
        val exception = SecurityException("Atlas controlled diagnostic; no Android service call attempted")
        output = "Simulated dispatch rejection (SecurityException): Android's rejection-handling path is being checked. No Intent was sent and no Termux command was executed. This does not prove Android itself rejected a real request."
        AtlasLogger.log(
            "dispatch_rejection_simulated",
            "Synthetic SecurityException classification test; no Android service call attempted; detail=${exception.message}"
        )
    }

    private fun runTestCommand(background: Boolean, useStdin: Boolean = false, expectedFailure: Boolean = false) {
        val mode = when {
            useStdin -> "one-shot stdin"
            expectedFailure -> "expected process failure"
            background -> "background"
            else -> "foreground terminal"
        }
        val processInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(processInfo)
        AtlasLogger.log(
            "command",
            "User requested harmless Termux test; mode=$mode; lifecycle=${lifecycle.currentState}; processImportance=${processInfo.importance}; resumedActivity=true"
        )
        if (packageManager.getPackageInfoCompat("com.termux") == null) {
            output = "Termux was not found. Install Termux and try again."
            AtlasLogger.log("command", "Termux package not found")
            return
        }

        cancelPendingTimeout()
        running = true
        output = "Sending $mode command to Termux…"
        AtlasLogger.log("command", "Preparing RUN_COMMAND intent; mode=$mode; executionId=$executionId")

        val executionId = UUID.randomUUID().toString()
        val callbackIntent = Intent(this, TermuxResultReceiver::class.java)
            .setAction("org.atlas.prototype.TERMUX_RESULT")
            .setData(Uri.parse("atlas-prototype://termux-callback/$executionId"))
            .putExtra("org.atlas.prototype.EXTRA_EXECUTION_ID", executionId)
        val flags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(
            this,
            executionId.hashCode(),
            callbackIntent,
            flags
        )

        val commandPath = when {
            useStdin -> "/data/data/com.termux/files/usr/bin/cat"
            expectedFailure || !background -> "/data/data/com.termux/files/usr/bin/sh"
            else -> "/data/data/com.termux/files/usr/bin/printf"
        }
        val commandArguments = when {
            useStdin -> emptyArray<String>()
            expectedFailure -> arrayOf("-c", "echo Atlas_expected_failure >&2; exit 23")
            !background -> arrayOf("-c", "sleep 12; echo Atlas_foreground_session_OK")
            else -> arrayOf("Atlas OK\\n")
        }
        PrototypeResultStore.requestStartedAtMs = SystemClock.elapsedRealtime()
        AtlasLogger.log("command", "Dispatch details: executionId=$executionId; path=$commandPath; args=${commandArguments.joinToString(" ")}; background=$background; sessionAction=${if (background) "none" else "0"}")

        val command = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", commandPath)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", commandArguments)
            putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", background)
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", if (expectedFailure) "Atlas expected-failure test" else "Atlas harmless test")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", if (expectedFailure) "Intentionally exits with code 23 to verify failure reporting." else if (!background) "Keeps a foreground terminal session alive for 12 seconds for Atlas diagnostics." else "Tests command output and optional one-shot stdin.")
            if (useStdin) putExtra("com.termux.RUN_COMMAND_STDIN", "Atlas stdin OK\\n")
            if (!background) putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
        }

        val serviceInfo = resolveServiceCompat(command)
        if (serviceInfo == null) {
            running = false
            output = "Integration unavailable: Termux RUN_COMMAND service could not be resolved. No command was sent."
            AtlasLogger.log("integration_error", "RUN_COMMAND service resolution failed before dispatch")
            return
        }
        AtlasLogger.log("integration_check", "RUN_COMMAND service resolved: ${serviceInfo.serviceInfo?.name}")

        val runCommandPermission = checkSelfPermission("com.termux.permission.RUN_COMMAND")
        AtlasLogger.log(
            "integration_check",
            "RUN_COMMAND permission state=${if (runCommandPermission == PackageManager.PERMISSION_GRANTED) "granted" else "not_granted"}"
        )
        if (runCommandPermission != PackageManager.PERMISSION_GRANTED) {
            running = false
            output = "Integration permission missing: Atlas does not currently hold com.termux.permission.RUN_COMMAND. Grant the Termux RUN_COMMAND permission to Atlas, then retry. No command was sent."
            AtlasLogger.log("integration_error", "RUN_COMMAND permission not granted; dispatch blocked before startService")
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(command)
                AtlasLogger.log("command", "RUN_COMMAND startForegroundService returned without exception; mode=$mode")
            } else {
                startService(command)
                AtlasLogger.log("command", "RUN_COMMAND startService returned without exception; mode=$mode")
            }
            output = "Request sent. Waiting for Termux…"

            val timeout = Runnable {
                if (running) {
                    running = false
                    output = "No result callback received within 30 seconds. Dispatch returned without an immediate Android exception, but Termux completion is unconfirmed. Treat this as Unknown, not command failure. Copy debug log for diagnosis."
                    AtlasLogger.log("timeout", "No callback within 30000ms; mode=$mode; elapsedSinceRequestMs=${PrototypeResultStore.elapsedSinceRequest()}; outcome=UNKNOWN")
                }
                pendingTimeout = null
            }
            pendingTimeout = timeout
            mainHandler.postDelayed(timeout, 30_000L)
        } catch (e: SecurityException) {
            cancelPendingTimeout()
            running = false
            output = "Android rejected the Termux request (SecurityException). Check RUN_COMMAND permission and Android background-launch restrictions. No successful dispatch was confirmed."
            AtlasLogger.log("dispatch_rejected", "SecurityException during RUN_COMMAND dispatch: ${e.message ?: "no details"}")
        } catch (e: android.content.ActivityNotFoundException) {
            cancelPendingTimeout()
            running = false
            output = "Termux RUN_COMMAND service could not be started (ActivityNotFoundException). Integration is unavailable; no command result was received."
            AtlasLogger.log("dispatch_rejected", "ActivityNotFoundException during RUN_COMMAND dispatch: ${e.message ?: "no details"}")
        } catch (e: IllegalStateException) {
            cancelPendingTimeout()
            running = false
            output = "Android refused to start the Termux service (IllegalStateException). This may be a service/background-start restriction; no command result was received."
            AtlasLogger.log("dispatch_rejected", "IllegalStateException during RUN_COMMAND dispatch: ${e.message ?: "no details"}")
        } catch (e: Exception) {
            cancelPendingTimeout()
            running = false
            output = "Unexpected Android dispatch error (${e.javaClass.simpleName}): ${e.message ?: "no details"}. No successful dispatch was confirmed."
            AtlasLogger.log("dispatch_error", "${e.javaClass.simpleName}: ${e.message ?: "no details"}")
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceCompat(intent: Intent) = if (Build.VERSION.SDK_INT >= 33) {
        packageManager.resolveService(intent, PackageManager.ResolveInfoFlags.of(0))
    } else {
        packageManager.resolveService(intent, 0)
    }

    @Suppress("DEPRECATION")
    private fun PackageManager.getPackageInfoCompat(name: String) = try {
        if (Build.VERSION.SDK_INT >= 33) {
            getPackageInfo(name, PackageManager.PackageInfoFlags.of(0))
        } else {
            getPackageInfo(name, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
