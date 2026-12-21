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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
        val identity = native.createIdentity(listOf(relay.url), listOf(relay.url))
        val account = identity.label
        val words = native.beginRecoveryWords(account)
        native.confirmRecoveryWords(account, words.confirmPositions.map { words.words[it.toInt() - 1] })
        assertTrue(native.backupSettings(account).enabled)

        val paused = Channel<Unit>(Channel.CONFLATED)
        val resumeAcknowledged = CompletableDeferred<Unit>()
        val runtime =
            object : MarmotInterface by native {
                override suspend fun pauseMaintenance(accountRef: String) {
                    native.pauseMaintenance(accountRef)
                    paused.send(Unit)
                }

                override suspend fun resumeMaintenance(accountRef: String) {
                    native.resumeMaintenance(accountRef)
                    resumeAcknowledged.complete(Unit)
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
            val before = relay.recordedRequests().size
            native.setRuntimeBackupBackgroundConditions(true, true)
            assertEquals(BackgroundBackupOutcomeFfi.NOT_STARTED, native.runDueBackupPass(account))
            assertFalse(relay.recordedRequests().drop(before).any { it.isBackupPointerRead(identity.accountIdHex) })
            native.setRuntimeBackupBackgroundConditions(false, false)

            val observedDuringWake =
                lifecycle.withResumedAccount(runtime, account) {
                    assertTrue("Native resume must finish before backup admission", resumeAcknowledged.isCompleted)
                    val resumedAt = relay.recordedRequests().size
                    native.setRuntimeBackupBackgroundConditions(true, true)
                    // The native scheduler can complete the pass before this call reaches the worker.
                    native.runDueBackupPass(account)
                    awaitBackupPointerRead(relay, resumedAt, identity.accountIdHex)
                }
            assertNotNull("The backup visit must be admitted after native resume", observedDuringWake)
            paused.receive()
        } finally {
            scope.cancel()
            paused.close()
        }
    }

    /** Requires a fresh pointer lookup for this account while the visit still owns its wake. */
    private suspend fun awaitBackupPointerRead(
        relay: LoopbackNostrRelay,
        offset: Int,
        accountIdHex: String,
    ) = withTimeout(15_000L) {
        while (relay.recordedRequests().drop(offset).none { it.isBackupPointerRead(accountIdHex) }) {
            delay(25L)
        }
    }

    /** A pointer lookup addresses the account's backup record by kind, author and identifier. */
    private fun JSONObject.isBackupPointerRead(accountIdHex: String): Boolean =
        optJSONArray("kinds")?.optInt(0) == BACKUP_POINTER_KIND &&
            optJSONArray("authors")?.optString(0) == accountIdHex &&
            optJSONArray("#d")?.length() == 1
}
