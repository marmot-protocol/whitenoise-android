package dev.ipf.whitenoise.android.state

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.BackgroundBackupOutcomeFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

private const val BACKUP_POINTER_KIND = 30078

/** Exercises the host's maintenance ordering against the shipped MDK and an isolated relay. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class HistoryBackupMaintenanceAndroidTest {
    /** A due pass declined while paused can reach the relay when the same background account resumes. */
    @Test
    fun backgroundPassReadsItsPointerAfterMaintenanceResumes() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "backup-maintenance-").toFile()
            try {
                LoopbackNostrRelay().use { relay ->
                    val relays = listOf(relay.url)
                    val options =
                        MarmotOptions(
                            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                            deployment =
                                marmotDeploymentWhiteNoise().copy(
                                    recoveryOperatedRelays = relays,
                                    discoveryIndexerRelays = relays,
                                    newGroupMediaEndpoints = emptyList(),
                                ),
                        )
                    val native = Marmot.newWithConfiguration(root.path, relays, options)
                    try {
                        withTimeout(60_000L) { assertDuePassResumes(native, relay) }
                    } finally {
                        native.shutdownAndClose()
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /** Holds the account in its ordinary background state, then admits the same pass under a maintenance wake. */
    private suspend fun assertDuePassResumes(
        native: Marmot,
        relay: LoopbackNostrRelay,
    ) {
        native.start()
        val account = native.createIdentity(listOf(relay.url), listOf(relay.url)).label
        val words = native.beginRecoveryWords(account)
        native.confirmRecoveryWords(account, words.confirmPositions.map { words.words[it.toInt() - 1] })

        val paused = Channel<Unit>(Channel.CONFLATED)
        val runtime =
            object : MarmotInterface by native {
                override suspend fun pauseMaintenance(accountRef: String) {
                    native.pauseMaintenance(accountRef)
                    paused.send(Unit)
                }
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val lifecycle =
                MarmotMaintenanceLifecycle(
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    initialRuntime = runtime,
                    initialRuntimeStarted = true,
                    initialAccounts = listOf(account),
                )
            lifecycle.setAppInForeground(false)
            paused.receive()
            native.setRuntimeBackupBackgroundConditions(true, true)
            val before = relay.recordedRequests().size
            assertEquals(BackgroundBackupOutcomeFfi.NOT_STARTED, native.runDueBackupPass(account))

            lifecycle.withResumedAccount(runtime, account) {
                native.runDueBackupPass(account)
                // Resume may already have started the work by the time the explicit pass is admitted.
                while (relay.recordedRequests().drop(before).none {
                        it.optJSONArray("kinds")?.optInt(0) == BACKUP_POINTER_KIND
                    }
                ) {
                    delay(50L)
                }
            }
            paused.receive()
        } finally {
            scope.cancel()
            paused.close()
        }
    }
}
