package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** A wipe replay needs separate evidence for account removal and ownership of shared camera and paste folders. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutgoingMediaWipeReplayTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context = RuntimeEnvironment.getApplication()
    private val leaving = StateRecords.accountSummary(label = "leaving", accountIdHex = "11".repeat(32))
    private val staying = StateRecords.accountSummary(label = "staying", accountIdHex = "22".repeat(32))

    /** A retained sign-out request does not prove the selected session ended, even after diagnostics settle. */
    @Test
    fun settlingDiagnosticsFirstCannotRetireAnInactiveWipesSession() =
        runBlocking {
            val departed = seedOutgoingMedia(context, leaving.label)
            val active = seedOutgoingMedia(context, staying.label)
            val directory = OutgoingMediaDirs.composerPaste(context.noBackupFilesDir).apply { mkdirs() }
            val paste = File(directory, "paste_812.jpg").apply { writeText("composer") }
            val original = appState(listOf(leaving, staying))
            assertTrue(original.prepareSignOutCleanup(leaving.label))
            val prior = requireNotNull(original.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertTrue(prior.outgoingOriginalsAtDeparture.isNotEmpty())

            val inactive = appState(listOf(staying, leaving))
            assertTrue(inactive.prepareAccountWipeCleanup(leaving.label, leaving.accountIdHex, retireSession = false))
            inactive.recordWipedAccountDeviceResidueCleanup(leaving.label)
            val removed = requireNotNull(inactive.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertTrue(removed.signOutPending)
            assertTrue(removed.outgoingOriginalsAtDeparture.isEmpty())
            // A previous release could already have saved the unconfirmed snapshot with this inactive wipe.
            val legacy = removed.copy(outgoingOriginalsAtDeparture = prior.outgoingOriginalsAtDeparture)
            assertTrue(inactive.accountWipeCleanupJournal().record(legacy))

            val restarted = appState(listOf(staying))
            val token = restarted.accountListLifetime.capture()
            assertTrue(restarted.reconcilePendingLastAccountDeviceResidue(restarted.accounts, token))
            val settled = requireNotNull(restarted.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertFalse(settled.deviceResiduePending)
            assertFalse(settled.retiresSession)
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(restarted.accounts, token).join() }

            assertNull(restarted.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertTrue(departed.journaled.none(File::exists))
            assertTrue((departed.loose + active.journaled + active.loose + paste).all(File::isFile))
        }

    /** A normal inventory can lose a readable entry. Its individual local lookup still succeeds. */
    @Test
    fun missingWipeAccountInPopulatedInventoryKeepsQueuedMedia() =
        runBlocking {
            val original = appState(listOf(leaving, staying))
            val retained = seedOutgoingMedia(context, leaving.label)
            assertTrue(original.prepareAccountWipeCleanup(leaving.label, leaving.accountIdHex, retireSession = true))
            val intent = requireNotNull(original.readAccountWipeCleanup { pendingFor(leaving.label) })
            val probes = mutableListOf<String>()
            val native =
                nativeBoundary { method, args ->
                    when (method) {
                        "listAccounts" -> listOf(staying)
                        "accountNip65Relays" -> {
                            probes += args.first() as String
                            emptyList<String>()
                        }
                        else -> error("unexpected call: $method")
                    }
                }
            val restarted = appState(listOf(staying), AppMarmotRuntime(rootPath = "test", marmot = native))
            val inventory = restarted.marmotIo { listAccounts() }
            val token = restarted.accountListLifetime.capture()
            assertTrue(restarted.reconcilePendingLastAccountDeviceResidue(inventory, token))
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(inventory, token).join() }

            assertEquals(listOf(leaving.label), probes)
            assertEquals(intent, restarted.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertTrue((retained.journaled + retained.loose).all(File::isFile))
        }

    /** The first listed profile owns the current session. Each instance reopens the same app-private journal. */
    private fun appState(
        accounts: List<AccountSummaryFfi>,
        runtime: AppMarmotRuntime? = null,
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        accounts = accounts,
        activeAccountRef = accounts.first().label,
        initialMarmotRuntime = runtime,
    )

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}
