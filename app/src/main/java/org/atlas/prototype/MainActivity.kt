package org.atlas.prototype

import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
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
    private var output by mutableStateOf("Tap the button to run a harmless test command in Termux.")
    private var running by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AtlasLogger.initialize(applicationContext)
        AtlasLogger.log("ui", "MainActivity created")

        PrototypeResultStore.onResult = { result ->
            runOnUiThread {
                output = result
                running = false
                AtlasLogger.log("ui", "Result displayed in app; textLength=${result.length}")
            }
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text("Atlas Prototype", style = MaterialTheme.typography.headlineMedium)
                        Text("Experiment 1 · Termux command and result")
                        Button(
                            onClick = { runTestCommand() },
                            enabled = !running,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (running) "Waiting for Termux…" else "Run test command")
                        }
                        Button(
                            onClick = { copyDebugLog() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Copy debug log")
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Result", style = MaterialTheme.typography.titleMedium)
                        Text(output, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    private fun copyDebugLog() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Atlas debug log", AtlasLogger.readAll()))
        Toast.makeText(this, "Debug log copied to clipboard", Toast.LENGTH_SHORT).show()
        AtlasLogger.log("diagnostics", "User copied debug log to clipboard")
    }

    private fun runTestCommand() {
        AtlasLogger.log("command", "User requested harmless Termux test")
        if (packageManager.getPackageInfoCompat("com.termux") == null) {
            output = "Termux was not found. Install Termux and try again."
            AtlasLogger.log("command", "Termux package not found")
            return
        }

        running = true
        output = "Sending command to Termux…"
        AtlasLogger.log("command", "Preparing RUN_COMMAND intent")

        val callbackIntent = Intent(this, TermuxResultReceiver::class.java)
            .setAction("org.atlas.prototype.TERMUX_RESULT")
        val flags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(
            this,
            (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
            callbackIntent,
            flags
        )

        val command = Intent("com.termux.RUN_COMMAND").apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/printf")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("Atlas OK\\n"))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Atlas harmless test")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Prints a fixed test string.")
        }

        try {
            startService(command)
            output = "Request sent. Waiting for Termux…"
            AtlasLogger.log("command", "RUN_COMMAND service start requested successfully")
        } catch (e: Exception) {
            running = false
            output = "Could not start Termux command service: ${e.javaClass.simpleName}: ${e.message ?: "no details"}"
            AtlasLogger.log("command_error", "${e.javaClass.simpleName}: ${e.message ?: "no details"}")
        }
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
