package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.downloadAttachmentPlaintext
import dev.ipf.whitenoise.android.state.endAccountMediaSends
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.state.runMainLooperTest
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.common.topNoticeFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

/**
 * A Save still downloading its file when the user switches accounts finishes with one copy and one message, and leaves
 * nothing of the old account in memory. Cancel and Sign Out & Wipe still stop it after the switch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentSaveAccountSwitchTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var outputFile: File
    private lateinit var provider: RecordingMediaProvider
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Opens a chat of the active account over real downloads that the test releases. */
    @Before
    fun setUp() {
        outputFile = File.createTempFile("switch-save", ".bin")
        provider = RecordingMediaProvider(outputFile, context.contentResolver)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        fixture = MediaDownloadIntegrationFixture(accounts = listOf(stateBAccount(ACCOUNT, "a0".repeat(32))))
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
    }

    /** Stops leftover transfers and removes the private files. */
    @After
    fun tearDown() {
        controller.onCleared()
        fixture.close()
        ShadowContentResolver.reset()
        outputFile.delete()
    }

    @Test
    fun aMessageSaveFinishesAfterAnAccountSwitch() =
        runMainLooperTest {
            openChat()
            val save = saveMessageAsync()
            val download = fixture.entered.receive()
            switchAccount()

            download.succeed(PAYLOAD)

            report(save.await())
            assertEquals(AppText.Resource(R.string.shared_media_saved), noticeOutsideTheChat()?.title)
            assertOneCopyAndNothingInMemory()
        }

    /** Leaving the chat for the chat list removes its notices too, so the result shows there instead. */
    @Test
    fun aMessageSaveReportsAfterItsChatCloses() =
        runMainLooperTest {
            openChat()
            val save = saveMessageAsync()
            val download = fixture.entered.receive()
            fixture.state.clearActiveConversation()

            download.succeed(PAYLOAD)

            report(save.await())
            assertEquals(AppText.Resource(R.string.shared_media_saved), noticeOutsideTheChat()?.title)
        }

    /** A folder choice cancelled after the switch is reported on the current screen as well. */
    @Test
    fun aCancelledSaveReportsAfterAnAccountSwitch() {
        openChat()
        switchAccount()

        report(MessageAttachmentSaveSummary(0, 1, firstFailure = DocumentDestinationCancelledException()))

        assertEquals(AppText.Resource(R.string.document_save_cancelled), noticeOutsideTheChat()?.title)
    }

    /** A profile opened over the chat draws the notices then, so the result must not belong to the chat alone. */
    @Test
    fun aMessageSaveReportsOverItsOpenChat() {
        openChat()

        report(MessageAttachmentSaveSummary(savedCount = 1, totalCount = 1))

        assertEquals(AppText.Resource(R.string.shared_media_saved), noticeOutsideTheChat()?.title)
        assertEquals(AppText.Resource(R.string.shared_media_saved), noticeIn(CHAT)?.title)
    }

    /** A save can finish while the app is away, and a notification can then bring the user back into another chat. */
    @Test
    fun aMessageSaveReportsInTheChatOpenedAfterIt() {
        openChat()
        report(MessageAttachmentSaveSummary(savedCount = 1, totalCount = 1))

        openChat(OTHER_CHAT)

        assertEquals(AppText.Resource(R.string.shared_media_saved), noticeIn(OTHER_CHAT)?.title)
    }

    /** A cancelled folder choice follows the user into another chat like a finished save. */
    @Test
    fun aCancelledSaveReportsInTheChatOpenedAfterIt() {
        openChat()
        report(MessageAttachmentSaveSummary(0, 1, firstFailure = DocumentDestinationCancelledException()))

        openChat(OTHER_CHAT)

        assertEquals(AppText.Resource(R.string.document_save_cancelled), noticeIn(OTHER_CHAT)?.title)
    }

    @Test
    fun aViewerSaveFinishesAfterAnAccountSwitch() =
        runMainLooperTest {
            saveViewerPage()
            val download = fixture.entered.receive()
            switchAccount()

            download.succeed(PAYLOAD)

            while (fixture.state.transientNotice == null && fixture.state.toast == null) delay(1)
            assertEquals(AppText.Resource(R.string.media_saved), fixture.state.transientNotice?.title)
            assertNull(fixture.state.toast)
            assertOneCopyAndNothingInMemory()
        }

    /** A Save that joined a download the open chat had already started keeps that one download. */
    @Test
    fun aSaveThatJoinedADownloadFinishesAfterAnAccountSwitch() =
        runMainLooperTest {
            val view = async(Dispatchers.Main) { runCatching { downloadForTheChat() } }
            val download = fixture.entered.receive()
            val save = saveMessageAsync()
            fixture.awaitExplicitDemands(1)
            switchAccount()

            download.succeed(PAYLOAD)

            assertEquals(1, save.await().savedCount)
            view.await()
            assertOneCopyAndNothingInMemory()
        }

    /** The switch keeps only the download a Save needs, not one the closed chat had started. */
    @Test
    fun anAccountSwitchStillStopsOtherDownloads() =
        runMainLooperTest {
            val view = async(Dispatchers.Main) { runCatching { downloadForTheChat() } }
            fixture.entered.receive()

            switchAccount()

            assertFalse(isDownloading())
            view.join()
        }

    /** The user's Cancel still reaches a download that outlived the switch, and the Save reports one failure. */
    @Test
    fun cancellingTheDownloadAfterAnAccountSwitchFailsTheSave() =
        runMainLooperTest {
            saveViewerPage()
            fixture.entered.receive()
            switchAccount()

            fixture.state.cancelAttachmentDownload(request(0))

            while (fixture.state.toast == null) delay(1)
            assertEquals(AppText.Resource(R.string.media_save_failed), fixture.state.toast?.title)
            assertNothingSaved()
        }

    /** Sign Out & Wipe of the account left behind ends the Save and the download it kept running. */
    @Test
    fun wipingTheAccountAfterASwitchStopsTheSaveAndItsDownload() =
        runMainLooperTest {
            saveViewerPage()
            val download = fixture.entered.receive()
            switchAccount()

            holdAttachmentSaves(ACCOUNT) { fixture.state.endAccountMediaSends(ACCOUNT) }

            assertFalse("the kept download ends with its account", isDownloading())
            download.succeed(PAYLOAD)
            delay(SETTLE_MS)
            assertNull("a stopped Save reports nothing", fixture.state.toast)
            assertNothingSaved()
        }

    /** A Save copies its bytes out, so it must not fill the memory cache even without a download. */
    @Test
    fun aSaveFromTheEncryptedCacheLeavesNothingInMemory() =
        runMainLooperTest {
            fixture.disk.put(request(0).cacheKey(), PAYLOAD)

            assertEquals(1, saveMessageAsync().await().savedCount)

            assertEquals("the stored copy needs no download", 0, fixture.calls.size)
            assertPublishedAndNothingInMemory()
        }

    /** Starts Save on the chat message, as its menu does. */
    private fun CoroutineScope.saveMessageAsync() =
        async(Dispatchers.Main) {
            saveMessageMediaAttachments(
                context = context,
                controller = controller,
                messageIdHex = request(0).messageIdHex,
                attachments = listOf(IndexedAttachment(0, reference(0))),
                mine = false,
            )
        }

    /** Opens [chat] on screen, as the app shell does. */
    private fun openChat(chat: ConversationNoticeDestination = CHAT) {
        fixture.state.setActiveConversationFromUi(chat.accountRef, chat.groupIdHex, dismissOpened = false)
    }

    /** Reports a message save, as the message menu and the selection bar do. */
    private fun report(summary: MessageAttachmentSaveSummary) {
        fixture.state.presentAttachmentSaveOutcome(context, summary)
    }

    /** The notice that a screen outside the chat, such as another account's chat list, draws. */
    private fun noticeOutsideTheChat() = noticeIn(null)

    /** The notice that the screen in front draws when it belongs to [chat], or to no chat. */
    private fun noticeIn(chat: ConversationNoticeDestination?): TransientNotice? {
        val notice = fixture.state.transientNotice
        return topNoticeFor(notice, owner = true, scope = chat)
    }

    /** Starts Save in a full-screen viewer that has closed by the time the result is known. */
    private fun saveViewerPage() {
        val page = MediaViewerPage(request(0).messageIdHex, 0, reference(0), false, "sender", 1uL)
        saveMediaViewerPage(context, controller, page) { false }
    }

    /** Downloads the same photo on its own, as the open chat's bubble does. */
    private suspend fun downloadForTheChat() =
        fixture.state.downloadAttachmentPlaintext(
            request = request(0),
            reference = reference(0),
            priority = AttachmentDownloadPriority.Automatic,
            persistInteractiveIntent = false,
        )

    /** Switches to another account through the app's own cache teardown. */
    private fun switchAccount() = fixture.state.switchMediaSessionForTest("other-account")

    /** Whether the shared download of the photo still runs. */
    private fun isDownloading(): Boolean =
        fixture.state.downloads.inFlightAttachmentAcquisitions
            .isActive(request(0).cacheKey())

    /** Checks that one download ended in one published photo, with no plaintext left in memory. */
    private fun assertOneCopyAndNothingInMemory() {
        assertEquals("the photo is downloaded once", 1, fixture.calls.size)
        assertPublishedAndNothingInMemory()
    }

    /** Checks the one published photo and the empty memory cache. */
    private fun assertPublishedAndNothingInMemory() {
        assertEquals(1, provider.insertCount)
        assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deleteCount)
        assertArrayEquals(PAYLOAD, outputFile.readBytes())
        assertNull(fixture.state.cachedMediaPlaintext(request(0).cacheKey()))
    }

    /** Checks that a stopped Save published no photo and showed no success. */
    private fun assertNothingSaved() {
        assertNull(provider.updatedValues)
        assertNull(fixture.state.transientNotice)
    }

    private companion object {
        const val SETTLE_MS = 200L
        val CHAT = ConversationNoticeDestination(ACCOUNT, MediaDownloadIntegrationFixture.GROUP)
        val OTHER_CHAT = ConversationNoticeDestination(ACCOUNT, "0b".repeat(16))
        val PAYLOAD = "photo bytes of the first account".encodeToByteArray()
    }
}
