package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.pendingFcmTokenDelete
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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

    private val context = RuntimeEnvironment.getApplication().also(::prepareWipeAccountDirectory)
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

    /** Before the upgrade, settling a device token could mark an omitted but still readable account removed. */
    @Test
    fun oldTokenSettlementCannotRetireQueuedMediaAtStartupOrActivation() =
        runBlocking {
            val original = appState(listOf(leaving))
            val queued = seedOutgoingMedia(context, leaving.label)
            assertTrue(original.prepareAccountWipeCleanup(leaving.label, leaving.accountIdHex, retireSession = true))
            writeLegacyRemoval(tokenPending = false)
            val native =
                nativeBoundary { method, _ ->
                    check(method == "accountNip65Relays")
                    emptyList<String>()
                }
            val restarted = appState(listOf(staying), AppMarmotRuntime(rootPath = "test", marmot = native))
            val token = restarted.accountListLifetime.capture()
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(restarted.accounts, token).join() }
            assertFalse(requireNotNull(restarted.readAccountWipeCleanup { pendingFor(leaving.label) }).removed)
            assertTrue(appState(listOf(leaving, staying)).clearWipedDrafts(leaving.label))
            assertTrue((queued.journaled + queued.loose).all(File::isFile))
            val collections = AttachmentCollectionJournal(context.noBackupFilesDir)
            assertEquals("op-${leaving.label}", collections.read(leaving.label, "group").single().id)
        }

    /** A second device-token handoff must not turn an old removal flag into deletion permission. */
    @Test
    fun legacyTokenIntentSettlesIndependentlyOfAccountDeparture() =
        runBlocking {
            val original = appState(listOf(leaving))
            assertTrue(original.prepareAccountWipeCleanup(leaving.label, leaving.accountIdHex, retireSession = true))
            writeLegacyRemoval(tokenPending = true)
            val delivery = appState(emptyList()).notificationDelivery
            val uncovered =
                reconcilePendingFcmDeleteJournal(
                    context,
                    delivery.pushTokenStore,
                    delivery.pushWakeStorageDispatcher,
                    authoritativeAccounts = emptyList(),
                    wipeInProgress = false,
                )
            assertEquals(emptySet<String>(), uncovered)
            assertTrue(delivery.pushTokenStore.pendingFcmTokenDelete())
            val pending = requireNotNull(original.readAccountWipeCleanup { pendingFor(leaving.label) })
            assertFalse(pending.fcmTokenDelete)
            assertFalse(pending.removed)
        }

    /** A legacy record can still be retired after both the local lookup and storage confirm removal. */
    @Test
    fun verifiedLegacyRemovalReleasesItsOwnFiles() =
        replayEmptyInventory(removed = true, legacy = true) { throw MarmotKitException.UnknownAccount(leaving.label) }

    /** Reproduce the on-disk format that lacked independent evidence of native departure. */
    private fun writeLegacyRemoval(tokenPending: Boolean) {
        val name = accountWipeJournalFileName(leaving.label)
        val file = context.noBackupFilesDir.resolve("account-wipe-cleanup/$name")
        val entry = JSONObject(file.readText()).put("removed", true).put("fcmTokenDelete", tokenPending)
        entry.remove("departureConfirmed")
        entry.remove("reconstructed")
        file.writeText(entry.toString())
    }

    /** The process stopped after native removal but before marking this sole account removed in the journal. */
    @Test
    fun lastAccountRemovalReleasesOnlyItsFilesBeforeDeviceReconciliation() =
        replayEmptyInventory(removed = true) { throw MarmotKitException.UnknownAccount(leaving.label) }

    /** A best-effort list can omit a readable account. Its originals and pending wipe must remain intact. */
    @Test
    fun emptyInventoryCannotRetireAnAccountThatStillExists() = replayEmptyInventory(removed = false) { emptyList() }

    /** A failed local read cannot prove a native removal. */
    @Test
    fun unreadableLastAccountKeepsItsOriginals() =
        replayEmptyInventory(removed = false) {
            throw MarmotKitException.Runtime("storage unavailable")
        }

    /** MDK may report UnknownAccount when the record in a still-present folder cannot be inspected. */
    @Test
    fun anOmittedAccountWithAStorageEntryKeepsItsMedia() {
        val folder = attachmentHandoffAccountsRoot(context).resolve(leaving.label)
        assertTrue(folder.mkdir())
        try {
            replayEmptyInventory(removed = false) { throw MarmotKitException.UnknownAccount(leaving.label) }
        } finally {
            assertTrue(folder.delete())
        }
    }

    /** Replay the persisted intent without importing the account or running device-level cleanup. */
    private fun replayEmptyInventory(
        removed: Boolean,
        legacy: Boolean = false,
        lookup: () -> List<String>,
    ) = runBlocking {
        val original = appState(listOf(leaving))
        val queued = seedOutgoingMedia(context, leaving.label)
        assertTrue(original.prepareAccountWipeCleanup(leaving.label, leaving.accountIdHex, retireSession = true))
        if (legacy) writeLegacyRemoval(tokenPending = false)
        val intent = requireNotNull(original.readAccountWipeCleanup { pendingFor(leaving.label) })
        assertFalse(intent.removed)
        val unrelated = seedOutgoingMedia(context, staying.label)
        val diagnostics = File(context.filesDir, "startup_diagnostics/latest.txt")
        diagnostics.parentFile?.mkdirs()
        diagnostics.writeText("startup sample")
        val probes = mutableListOf<String>()
        val native =
            nativeBoundary { method, args ->
                when (method) {
                    "listAccounts" -> emptyList<AccountSummaryFfi>()
                    "accountNip65Relays" -> {
                        probes += args.first() as String
                        lookup()
                    }
                    else -> error("unexpected call: $method")
                }
            }
        val restarted = appState(emptyList(), AppMarmotRuntime(rootPath = "test", marmot = native))
        val token = restarted.accountListLifetime.capture()
        val inventory = restarted.marmotIo { listAccounts() }
        withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(inventory, token).join() }
        assertEquals(listOf(leaving.label), probes)
        assertTrue(diagnostics.isFile)
        assertTrue((unrelated.journaled + unrelated.loose).all(File::isFile))
        val pending = requireNotNull(restarted.readAccountWipeCleanup { pendingFor(leaving.label) })
        if (removed) {
            assertTrue(queued.journaled.none(File::exists))
            assertTrue(pending.removed && pending.deviceResidueOnly && pending.deviceResiduePending)
        } else {
            assertTrue((queued.journaled + queued.loose).all(File::isFile))
            assertEquals(intent, pending)
        }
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
        activeAccountRef = accounts.firstOrNull()?.label,
        initialMarmotRuntime = runtime,
    )

    private companion object {
        const val TIMEOUT_MS = 20_000L
    }
}

/** Give a mocked native runtime a readable account parent, as a completed wipe leaves behind. */
internal fun prepareWipeAccountDirectory(context: Context) {
    val directory = attachmentHandoffAccountsRoot(context)
    check(directory.isDirectory || directory.mkdirs())
}
