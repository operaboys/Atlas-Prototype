package org.atlas.prototype.infrastructure.termux

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class G2AndroidRunCommandTransportTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val command = G2TermuxCommand(
        executionId = "g2-execution-0001",
        phase = G2TermuxProtocol.PARENT_PREFLIGHT,
        resultDirectoryId = "result-preflight-0001",
        resultDirectoryPath = G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-preflight-0001",
        callbackAction = G2TermuxProtocol.CALLBACK_ACTION,
        executable = G2TermuxProtocol.TERMUX_BASH,
        arguments = listOf(
            "-c",
            "printf 'ATLAS_G2_RESULT_V1\\n'",
            "atlas-g2",
            G2TermuxProtocol.FIXTURE_PARENT_PATH,
            G2TermuxProtocol.FIXTURE_PARENT_PATH + "/child-folder",
            G2TermuxProtocol.RESULTS_ROOT_PATH + "/result-preflight-0001",
            "g2-execution-0001",
            G2TermuxProtocol.PARENT_PREFLIGHT,
            "result-preflight-0001",
            G2TermuxProtocol.ACTION_TYPE
        ),
        workingDirectory = G2TermuxProtocol.FIXTURE_PARENT_PATH
    )

    private class FakeInspector(
        var inspection: G2TermuxServiceInspection =
            G2TermuxServiceInspection.Available(
                versionName = "0.118.3",
                enabled = true,
                exported = true,
                permission = G2AndroidTermuxContract.PERMISSION_RUN_COMMAND
            ),
        var permissionGranted: Boolean = true
    ) : G2TermuxPackageInspector {
        override fun inspectRunCommandService() = inspection
        override fun hasRunCommandPermission() = permissionGranted
    }

    private fun pendingIntent(): PendingIntent =
        PendingIntent.getActivity(
            context,
            501,
            Intent(context, org.atlas.prototype.MainActivity::class.java),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT
        )

    @Test
    fun prepareBuildsOfficialExplicitIntentWithoutStartingTermuxService() {
        val inspector = FakeInspector()
        val pending = pendingIntent()
        var pendingFactoryCalls = 0
        var serviceStarts = 0
        var captured: Intent? = null
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pending
            },
            packageInspector = inspector,
            serviceStarter = G2AndroidTermuxServiceStarter { intent ->
                serviceStarts++
                captured = Intent(intent)
                ComponentName(
                    G2AndroidTermuxContract.PACKAGE_NAME,
                    G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME
                )
            }
        )

        assertEquals(
            G2TermuxTransportPreparation.Ready,
            transport.prepare(command)
        )
        assertEquals(1, pendingFactoryCalls)
        assertEquals("prepare() must never cross the Termux IPC boundary.", 0, serviceStarts)

        assertEquals(
            G2TermuxTransportReceipt.ACCEPTED,
            transport.dispatch(command)
        )
        assertEquals(1, serviceStarts)

        val intent = requireNotNull(captured) { "The fake service starter did not receive an Intent." }
        assertEquals(G2AndroidTermuxContract.PACKAGE_NAME, intent.component?.packageName)
        assertEquals(G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME, intent.component?.className)
        assertEquals(G2AndroidTermuxContract.ACTION_RUN_COMMAND, intent.action)
        assertEquals(
            command.executable,
            intent.getStringExtra(G2AndroidTermuxContract.EXTRA_COMMAND_PATH)
        )
        assertArrayEquals(
            command.arguments.toTypedArray(),
            intent.getStringArrayExtra(G2AndroidTermuxContract.EXTRA_ARGUMENTS)
        )
        assertEquals(
            command.workingDirectory,
            intent.getStringExtra(G2AndroidTermuxContract.EXTRA_WORKDIR)
        )
        assertEquals(G2AndroidTermuxContract.RUNNER_APP_SHELL, intent.getStringExtra(G2AndroidTermuxContract.EXTRA_RUNNER))
        assertEquals(
            G2AndroidTermuxContract.COMMAND_LABEL,
            intent.getStringExtra(G2AndroidTermuxContract.EXTRA_COMMAND_LABEL)
        )
        assertSame(
            pending,
            intent.getParcelableExtra<PendingIntent>(G2AndroidTermuxContract.EXTRA_PENDING_INTENT)
        )
        assertEquals(
            command.resultDirectoryPath,
            intent.getStringExtra(G2AndroidTermuxContract.EXTRA_RESULT_DIRECTORY)
        )
        assertNull(intent.getStringExtra("com.termux.RUN_COMMAND_STDIN"))
    }

    @Test
    fun missingRunCommandPermissionIsRejectedBeforeCallbackPreparationOrIpc() {
        val inspector = FakeInspector(permissionGranted = false)
        var pendingFactoryCalls = 0
        var serviceStarts = 0
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pendingIntent()
            },
            packageInspector = inspector,
            serviceStarter = G2AndroidTermuxServiceStarter {
                serviceStarts++
                ComponentName(G2AndroidTermuxContract.PACKAGE_NAME, G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME)
            }
        )

        val result = transport.prepare(command)
        assertTrue(result is G2TermuxTransportPreparation.RejectedBeforeIpc)
        assertEquals(0, pendingFactoryCalls)
        assertEquals(0, serviceStarts)
    }

    @Test
    fun unsupportedTermuxVersionIsRejectedBeforeCallbackPreparationOrIpc() {
        val inspector = FakeInspector(
            inspection = G2TermuxServiceInspection.Available(
                versionName = "0.114.9",
                enabled = true,
                exported = true,
                permission = G2AndroidTermuxContract.PERMISSION_RUN_COMMAND
            )
        )
        var pendingFactoryCalls = 0
        var serviceStarts = 0
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pendingIntent()
            },
            packageInspector = inspector,
            serviceStarter = G2AndroidTermuxServiceStarter {
                serviceStarts++
                ComponentName(G2AndroidTermuxContract.PACKAGE_NAME, G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME)
            }
        )

        val result = transport.prepare(command)
        assertTrue(result is G2TermuxTransportPreparation.RejectedBeforeIpc)
        assertEquals(0, pendingFactoryCalls)
        assertEquals(0, serviceStarts)
    }

    @Test
    fun invalidCommandShapeIsRejectedBeforePendingIntentCreation() {
        val inspector = FakeInspector()
        var pendingFactoryCalls = 0
        var serviceStarts = 0
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pendingIntent()
            },
            packageInspector = inspector,
            serviceStarter = G2AndroidTermuxServiceStarter {
                serviceStarts++
                ComponentName(G2AndroidTermuxContract.PACKAGE_NAME, G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME)
            }
        )

        val invalid = command.copy(
            arguments = command.arguments.toMutableList().also { it[4] = "/tmp/outside-fixture" }
        )
        val result = transport.prepare(invalid)

        assertTrue(result is G2TermuxTransportPreparation.RejectedBeforeIpc)
        assertEquals(0, pendingFactoryCalls)
        assertEquals(0, serviceStarts)
    }

    @Test
    fun serviceStartExceptionRemainsUnknownAfterDispatchAttempt() {
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory { pendingIntent() },
            packageInspector = FakeInspector(),
            serviceStarter = G2AndroidTermuxServiceStarter {
                throw SecurityException("synthetic test failure")
            }
        )

        assertEquals(G2TermuxTransportPreparation.Ready, transport.prepare(command))
        assertEquals(G2TermuxTransportReceipt.UNKNOWN, transport.dispatch(command))
    }

    @Test
    fun serviceStartReturningNullRemainsUnknown() {
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory { pendingIntent() },
            packageInspector = FakeInspector(),
            serviceStarter = G2AndroidTermuxServiceStarter { null }
        )

        assertEquals(G2TermuxTransportPreparation.Ready, transport.prepare(command))
        assertEquals(G2TermuxTransportReceipt.UNKNOWN, transport.dispatch(command))
    }
    @Test
    fun oversizedIntentArgumentsAreRejectedBeforePendingIntentCreation() {
        var pendingFactoryCalls = 0
        var serviceStarts = 0
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pendingIntent()
            },
            packageInspector = FakeInspector(),
            serviceStarter = G2AndroidTermuxServiceStarter {
                serviceStarts++
                ComponentName(G2AndroidTermuxContract.PACKAGE_NAME, G2AndroidTermuxContract.RUN_COMMAND_SERVICE_NAME)
            }
        )
        val oversized = command.copy(
            arguments = command.arguments.toMutableList().also { it[1] = "x".repeat(9 * 1024) }
        )

        val result = transport.prepare(oversized)

        assertTrue(result is G2TermuxTransportPreparation.RejectedBeforeIpc)
        assertEquals(0, pendingFactoryCalls)
        assertEquals(0, serviceStarts)
    }

    @Test
    fun resultDirectoryPathMustMatchItsRegisteredIdentity() {
        var pendingFactoryCalls = 0
        val transport = G2AndroidRunCommandTransport(
            context = context,
            pendingIntentFactory = G2AndroidResultPendingIntentFactory {
                pendingFactoryCalls++
                pendingIntent()
            },
            packageInspector = FakeInspector(),
            serviceStarter = G2AndroidTermuxServiceStarter { null }
        )
        val mismatched = command.copy(
            resultDirectoryPath = G2TermuxProtocol.RESULTS_ROOT_PATH + "/different-result-directory"
        )

        val result = transport.prepare(mismatched)

        assertTrue(result is G2TermuxTransportPreparation.RejectedBeforeIpc)
        assertEquals(0, pendingFactoryCalls)
    }


}
