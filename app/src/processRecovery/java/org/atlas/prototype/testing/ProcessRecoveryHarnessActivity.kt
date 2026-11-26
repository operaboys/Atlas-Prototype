package org.atlas.prototype.testing

import android.app.Activity
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * Test-only preparation surface for host-controlled WorkManager process-death experiments.
 *
 * This Activity exists only in the processRecovery build variant. It prepares the fixture,
 * moves its task to the background, and remains alive until the independent ADB host kills
 * the target process. It never dispatches a Termux command.
 */
class ProcessRecoveryHarnessActivity : Activity() {

    private var signalReadyWhenStopped = false
    private var readyMarkerWritten = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as? ProcessRecoveryTestApplication
        if (app == null) {
            Log.e(TAG, "HARNESS_FAILED unexpected Application class")
            finish()
            return
        }

        val scenario = intent.getStringExtra(EXTRA_SCENARIO)
        if (scenario == null || scenario !in SUPPORTED_SCENARIOS) {
            app.signalMarker(ProcessRecoveryTestApplication.MARKER_HARNESS_FAILED)
            Log.e(TAG, "HARNESS_FAILED unsupported scenario=" + scenario)
            finish()
            return
        }

        Log.i(TAG, "HARNESS_ACTIVITY_STARTED pid=" + Process.myPid() + " scenario=" + scenario)
        Thread({
            try {
                app.prepareScenario(scenario)
                runOnUiThread {
                    try {
                        signalReadyWhenStopped = true
                        check(moveTaskToBack(true)) {
                            signalReadyWhenStopped = false
                            "Could not move the harness Activity task to the background"
                        }
                    } catch (failure: Throwable) {
                        app.signalMarker(ProcessRecoveryTestApplication.MARKER_HARNESS_FAILED)
                        Log.e(TAG, "HARNESS_FAILED while backgrounding", failure)
                    }
                }
            } catch (failure: Throwable) {
                app.signalMarker(ProcessRecoveryTestApplication.MARKER_HARNESS_FAILED)
                Log.e(TAG, "HARNESS_FAILED during preparation", failure)
            }
        }, "process-recovery-prepare").start()
    }

    override fun onStop() {
        super.onStop()
        if (signalReadyWhenStopped && !readyMarkerWritten) {
            readyMarkerWritten = true
            val app = application as ProcessRecoveryTestApplication
            app.signalMarker(ProcessRecoveryTestApplication.MARKER_HARNESS_READY)
            Log.i(TAG, "HARNESS_READY activityStopped=true pid=" + Process.myPid())
        }
    }

    companion object {
        const val EXTRA_SCENARIO = "scenario"
        const val SCENARIO_BEFORE_WORKER_START = "before-worker-start"
        const val SCENARIO_JOURNAL_COMMIT_BEFORE_ACK = "journal-commit-before-ack"
        const val SCENARIO_ACK_BEFORE_RECEIPT_CLEANUP = "ack-before-receipt-cleanup"
        const val SCENARIO_RETRY_SCHEDULED = "retry-scheduled"
        private val SUPPORTED_SCENARIOS = setOf(
            SCENARIO_BEFORE_WORKER_START,
            SCENARIO_JOURNAL_COMMIT_BEFORE_ACK,
            SCENARIO_ACK_BEFORE_RECEIPT_CLEANUP,
            SCENARIO_RETRY_SCHEDULED
        )
        private const val TAG = "AtlasProcessRecovery"
    }
}
