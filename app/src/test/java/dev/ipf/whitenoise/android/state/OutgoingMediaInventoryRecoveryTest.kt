package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.ui.conversation.media.createImageCaptureFile
import dev.ipf.whitenoise.android.ui.conversation.media.fileProviderUri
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

/** Outgoing-media recovery distinguishes a confirmed departure from an incomplete native inventory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutgoingMediaInventoryRecoveryTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context = RuntimeEnvironment.getApplication()

    /** A best-effort empty list may have omitted both accounts before either departure committed. */
    @Test
    fun emptyInventoryReplayKeepsUnconfirmedWipeAndSignOut() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seedOutgoingMedia(context, LEAVING)
            val surviving = seedOutgoingMedia(context, SURVIVING)
            assertTrue(original.prepareAccountWipeCleanup(LEAVING, account(LEAVING).accountIdHex, retireSession = true))
            assertTrue(original.prepareSignOutCleanup(SURVIVING))
            val diagnostics =
                File(context.filesDir, "startup_diagnostics/latest.txt").apply {
                    parentFile?.mkdirs()
                    writeText("startup sample")
                }

            val restarted = appState(emptyList())
            val token = restarted.accountListLifetime.capture()
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(emptyList(), token).join() }
            assertPresent(leaving.journaled + surviving.journaled)
            assertTrue(restarted.reconcilePendingLastAccountDeviceResidue(emptyList(), token))

            assertFalse(diagnostics.exists())
            assertPresent(leaving.journaled + leaving.loose + surviving.journaled + surviving.loose)
            val wipe = requireNotNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
            val signOut = requireNotNull(restarted.readAccountWipeCleanup { pendingFor(SURVIVING) })
            assertFalse(wipe.removed)
            assertTrue(wipe.deviceResiduePending)
            assertFalse(signOut.removed)
            assertTrue(signOut.voiceOnly)
        }

    /** A populated native list can omit an unreadable account, which does not confirm the requested sign-out. */
    @Test
    fun missingSignOutAccountInPopulatedInventoryKeepsQueuedMedia() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seedOutgoingMedia(context, LEAVING)
            assertTrue(original.prepareSignOutCleanup(LEAVING))

            val restarted = appState(listOf(account(SURVIVING)))
            val token = restarted.accountListLifetime.capture()
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(restarted.accounts, token).join() }

            assertPresent(leaving.journaled + leaving.loose)
            assertEquals(false, restarted.readAccountWipeCleanup { pendingFor(LEAVING)?.removed })
        }

    /** A durable removal covers that account's files even if native omitted another account entirely. */
    @Test
    fun emptyInventoryReplayClearsConfirmedWipeAndKeepsUnlistedAccountsMedia() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            val leaving = seedOutgoingMedia(context, LEAVING)
            val surviving = seedOutgoingMedia(context, SURVIVING)
            assertTrue(original.prepareAccountWipeCleanup(LEAVING, account(LEAVING).accountIdHex, retireSession = true))
            original.recordWipedAccountDeviceResidueCleanup(LEAVING)

            val restarted = appState(emptyList())
            val token = restarted.accountListLifetime.capture()
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(emptyList(), token).join() }

            assertGone(leaving.journaled + leaving.loose)
            assertPresent(surviving.journaled)
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
        }

    /** Deleting an inactive identity can identify its queued photos, but cannot own the active composer's files. */
    @Test
    fun inactiveWipeKeepsUnattributedPhotosAndReportsThem() =
        runBlocking {
            val state = appState(listOf(account(SURVIVING), account(LEAVING)))
            val leaving = seedOutgoingMedia(context, LEAVING)
            val surviving = seedOutgoingMedia(context, SURVIVING)
            val paste = unjournaledPaste()
            assertTrue(state.prepareAccountWipeCleanup(LEAVING, account(LEAVING).accountIdHex, retireSession = false))

            val report = state.wipeDecryptedMediaFromDisk(LEAVING, retireSession = false)

            assertTrue(report != null)
            assertGone(leaving.journaled)
            assertPresent(leaving.loose + surviving.journaled + surviving.loose + paste)
        }

    /** Older records can list another account's loose originals even though no session was retired. */
    @Test
    fun inactiveWipeReplayIgnoresLegacyUnattributedPhotoInventory() =
        runBlocking {
            val state = appState(listOf(account(SURVIVING), account(LEAVING)))
            val leaving = seedOutgoingMedia(context, LEAVING)
            val surviving = seedOutgoingMedia(context, SURVIVING)
            val paste = unjournaledPaste()
            val cleanup =
                AccountWipeCleanup(
                    account = LEAVING,
                    shareAccount = account(LEAVING).accountIdHex,
                    removed = true,
                    deviceResiduePending = true,
                    outgoingOriginalsAtDeparture = state.outgoingOriginalsAtDeparture(),
                )
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))

            val restarted = appState(listOf(account(SURVIVING)))
            val token = restarted.accountListLifetime.capture()
            withTimeout(TIMEOUT_MS) { restarted.retryAccountWipeCleanup(restarted.accounts, token).join() }
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })

            assertGone(leaving.journaled)
            assertPresent(leaving.loose + surviving.journaled + surviving.loose + paste)
        }

    /** Retiring a damaged record cannot block another account's sign-out after its sources and grace period end. */
    @Test
    fun aDeletedChatWithAnAgedMalformedRecordLetsAnotherAccountFinishSignOut() =
        runBlocking {
            val original = appState(listOf(account(LEAVING), account(SURVIVING)))
            var now = System.currentTimeMillis()
            val journal =
                AttachmentCollectionJournal(
                    context.noBackupFilesDir,
                    clock = { now },
                    draftSources = CollectionDraftSourceFiles(context),
                )
            val root = attachmentCollectionJournalDirectory(context.noBackupFilesDir)
            val operation = earlyOutgoingMediaOperation(SURVIVING, Uri.parse("content://external.provider/picture"))
            assertTrue(journal.write(operation))
            root.walkTopDown().single { it.extension == "json" }.apply {
                writeText("{truncated")
                assertTrue(setLastModified(now))
            }
            journal.deleteConversation(SURVIVING, operation.groupIdHex)
            val retired = root.walkTopDown().single { it.extension == "json" }
            assertTrue(requireNotNull(retired.parentFile).name.startsWith("retired-"))
            assertTrue(original.prepareSignOutCleanup(LEAVING))
            val restarted = appState(listOf(account(LEAVING).copy(signedOut = true), account(SURVIVING)))
            val registry = AttachmentCollectionRegistry(journal)
            registry.sweepExpired()
            assertTrue(retired.isFile)
            assertFalse(restarted.clearWipedDrafts(LEAVING, reportFailure = false))

            now += MALFORMED_COLLECTION_RECORD_TTL_MS + 1
            registry.sweepExpired()

            assertTrue(restarted.clearWipedDrafts(LEAVING))
            assertNull(restarted.readAccountWipeCleanup { pendingFor(LEAVING) })
            assertFalse(retired.exists())
        }

    /** A paste still visible in the composer before the account's first send. */
    private fun unjournaledPaste(): File {
        val directory = OutgoingMediaDirs.composerPaste(context.noBackupFilesDir)
        return File(directory.apply { mkdirs() }, "paste_123.jpg").apply { writeText("active paste") }
    }

    private fun assertGone(files: List<File>) = assertEquals(emptyList<File>(), files.filter(File::exists))

    private fun assertPresent(files: List<File>) = assertEquals(files, files.filter(File::exists))

    private fun account(label: String) =
        StateRecords.accountSummary(
            label = label,
            accountIdHex = "%08x".format(label.hashCode()),
            localSigning = true,
            externalSigning = false,
        )

    private fun appState(accounts: List<AccountSummaryFfi>) =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = accounts,
            activeAccountRef = accounts.firstOrNull()?.label,
        )

    private companion object {
        const val LEAVING = "leaving"
        const val SURVIVING = "surviving"
        const val TIMEOUT_MS = 20_000L
    }
}

/** The retained files for a journaled send, plus captures that no send names. */
internal class SeededOutgoingMedia(
    val journaled: List<File>,
    val loose: List<File>,
)

/** A send holding unprepared photos (a capture and a collection copy), plus a capture no record names. */
internal fun seedOutgoingMedia(
    context: Context,
    account: String,
): SeededOutgoingMedia {
    val capture = requireNotNull(createImageCaptureFile(context)).apply { writeText("capture") }
    val loose = requireNotNull(createImageCaptureFile(context)).apply { writeText("loose") }
    val operation = earlyOutgoingMediaOperation(account, fileProviderUri(context, capture))
    val copy =
        CollectionDraftSourceFiles(context).fileFor(context, operation, position = 0, suffix = ".jpg").apply {
            parentFile?.mkdirs()
            writeText("copy")
        }
    assertTrue(AttachmentCollectionJournal(context.noBackupFilesDir).write(operation))
    return SeededOutgoingMedia(journaled = listOf(capture, copy), loose = listOf(loose))
}

/** An early send that still needs to read its source URI. */
internal fun earlyOutgoingMediaOperation(
    account: String,
    uri: Uri,
    id: String = "op-$account",
): AttachmentCollectionOperation {
    val planned = listOf(PlannedCollectionItem("item", CollectionItemKind.DOCUMENT, 1L))
    val now = System.currentTimeMillis()
    return AttachmentCollectionOperation(
        id = id,
        accountRef = account,
        groupIdHex = "group",
        items = listOf(CollectionItem("item", uri.toString(), CollectionItemKind.DOCUMENT)),
        chunks = planAttachmentChunks(id, planned),
        createdAtMs = now,
        updatedAtMs = now,
        sentEarly = true,
    )
}
