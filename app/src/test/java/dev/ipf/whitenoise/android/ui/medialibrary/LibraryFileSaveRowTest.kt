package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.SignOutCompletion
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.state.installSignOutRuntime
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.conversation.media.MediaStoreWriteBarrier
import dev.ipf.whitenoise.android.ui.conversation.media.RecordingMediaProvider
import dev.ipf.whitenoise.android.ui.conversation.media.rememberDocumentSaveFallback
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.waitUntilIdleLooper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Save tapped on the production Files row belongs to the app: it publishes one file and shows one message after its
 * row, the whole library or its account's session is gone. Only retiring the account or removing the message stops it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
class LibraryFileSaveRowTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private lateinit var outputFile: File
    private lateinit var provider: RecordingMediaProvider
    private var libraryShown by mutableStateOf(true)
    private var rowShown by mutableStateOf(true)
    private val row =
        SharedMediaRow(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0).copy(mediaType = "application/pdf", fileName = "report.pdf"),
            mine = false,
            recordedAt = 1uL,
            sender = "sender",
        )

    /** Mounts the production row in a library that owns the picker, over real downloads the test releases. */
    @Before
    fun setUp() {
        outputFile = File.createTempFile("library-save", ".bin")
        provider = RecordingMediaProvider(outputFile, context.contentResolver)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        fixture = MediaDownloadIntegrationFixture(accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_HEX)))
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
        composeRule.setUiOtherContent {
            if (libraryShown) {
                val scope = rememberCoroutineScope()
                val shares = remember { LibraryFileShares(scope) {} }
                val fallback = rememberDocumentSaveFallback(fixture.state, MediaDownloadIntegrationFixture.GROUP)
                if (rowShown) {
                    FileLibraryRow(
                        row = row,
                        controller = controller,
                        appState = fixture.state,
                        documentSaveFallback = fallback,
                        shares = shares,
                    )
                }
            }
        }
    }

    /** Stops leftover transfers and removes the private files. */
    @After
    fun tearDown() {
        fixture.close()
        ShadowContentResolver.reset()
        outputFile.delete()
    }

    /** Scrolling the row away mid-download still saves one file with one message, and offers no second Save. */
    @Test fun aSaveFinishesAfterItsRowScrollsAway() {
        tapSaveAndAwaitDownload()
        assertActionsShown(0)
        composeRule.runOnIdle { rowShown = false }
        composeRule.runOnIdle { rowShown = true }
        // The returning row still shows the save as running in place of its actions.
        assertActionsShown(0)
        composeRule.runOnIdle { rowShown = false }
        composeRule.waitForIdle()

        fixture.calls.single().succeed(PAYLOAD)

        awaitOneSavedFileAndMessage()
        composeRule.runOnIdle { rowShown = true }
        assertActionsShown(1)
    }

    /** Closing the library, which also clears its controller, does not stop the save either. */
    @Test fun aSaveFinishesAfterTheLibraryCloses() {
        tapSaveAndAwaitDownload()
        closeLibrary()

        fixture.calls.single().succeed(PAYLOAD)

        awaitOneSavedFileAndMessage()
    }

    /** Switching to another account during the download changes neither the file nor its one message. */
    @Test fun aSaveFinishesAfterAnAccountSwitchDuringTheDownload() {
        tapSaveAndAwaitDownload()
        composeRule.runOnIdle { fixture.state.switchMediaSessionForTest("other-account") }
        closeLibrary()

        fixture.calls.single().succeed(PAYLOAD)

        awaitOneSavedFileAndMessage()
        assertEquals("the file is downloaded once", 1, fixture.calls.size)
        composeRule.runOnIdle {
            assertNull("the new session holds none of it", fixture.state.cachedMediaPlaintext(request(0).cacheKey()))
        }
    }

    /** The picker belongs to the closed library, so a save that needs it reports a failure instead of nothing. */
    @Test fun aSaveNeedingThePickerAfterTheLibraryClosesReportsAFailure() {
        provider.outputFailure = IOException("no Downloads")
        tapSaveAndAwaitDownload()
        closeLibrary()

        fixture.calls.single().succeed(PAYLOAD)

        awaitOneFailureMessage()
        assertNull(nextPicker())
    }

    /** A picker left open by the closing library ends its save with a message. */
    @Test fun aLibraryClosedBehindItsPickerReportsAFailure() {
        provider.outputFailure = IOException("no Downloads")
        tapSaveAndAwaitDownload()
        fixture.calls.single().succeed(PAYLOAD)
        composeRule.waitUntilIdleLooper { nextPicker() != null }

        closeLibrary()

        awaitOneFailureMessage()
    }

    /** Sign Out & Wipe settles the save even with its library closed: no file, no partial entry and no message. */
    @Test fun wipingTheAccountStopsAClosedLibrarysSave() {
        val barrier = MediaStoreWriteBarrier()
        val writing = AtomicBoolean()
        provider.onWrite = {
            writing.set(true)
            barrier.hold()
        }
        tapSaveAndAwaitDownload()
        fixture.calls.single().succeed(PAYLOAD)
        composeRule.waitUntilIdleLooper { writing.get() }
        closeLibrary()

        var deletedWhenSettled = 0
        val wipe =
            CoroutineScope(Dispatchers.Default).launch {
                holdAttachmentSaves(ACCOUNT) {
                    deletedWhenSettled = provider.deleteCount
                }
            }
        // The copy stays held until the wipe has started settling it.
        composeRule.waitUntilIdleLooper {
            AttachmentSaveSettlement.isSettling(ACCOUNT)
        }
        barrier.release()
        composeRule.waitUntilIdleLooper { wipe.isCompleted }

        assertEquals("the partial entry is gone before the wipe goes on", 1, deletedWhenSettled)
        assertNothingPublishedOrReported()
    }

    /** Sign Out & Wipe goes on without waiting for a slow download, whose save then writes nothing. */
    @Test fun wipingTheAccountDuringTheDownloadDoesNotWaitForIt() {
        tapSaveAndAwaitDownload()
        closeLibrary()

        val wipe = CoroutineScope(Dispatchers.Default).launch { holdAttachmentSaves(ACCOUNT) {} }
        composeRule.waitUntilIdleLooper { wipe.isCompleted }
        fixture.calls.single().succeed(PAYLOAD)
        composeRule.runOnIdle { libraryShown = true }
        composeRule.waitUntilIdleLooper { actionsShown() == 1 }

        assertEquals("nothing was even started in the public folder", 0, provider.insertCount)
        assertNothingPublishedOrReported()
    }

    /** A plain Sign out during the download publishes nothing and shows no message, though the account stays listed. */
    @Test fun signingOutDuringTheDownloadStopsTheSave() {
        fixture.state.installSignOutRuntime()
        tapSaveAndAwaitDownload()
        closeLibrary()

        val signOut = signOut()
        composeRule.waitUntilIdleLooper { signOut.isCompleted }
        fixture.calls.single().succeed(PAYLOAD)
        composeRule.runOnIdle { libraryShown = true }
        composeRule.waitUntilIdleLooper { actionsShown() == 1 }

        assertSignedOut(signOut)
        assertNothingPublishedOrReported()
    }

    /** A plain Sign out during the copy waits until the partial entry is gone, then signs out without a message. */
    @Test fun signingOutDuringTheCopyStopsTheSave() {
        val barrier = MediaStoreWriteBarrier()
        val writing = AtomicBoolean()
        val deletedAtSignOut = AtomicInteger(-1)
        provider.onWrite = {
            writing.set(true)
            barrier.hold()
        }
        fixture.state.installSignOutRuntime { deletedAtSignOut.set(provider.deleteCount) }
        tapSaveAndAwaitDownload()
        fixture.calls.single().succeed(PAYLOAD)
        composeRule.waitUntilIdleLooper { writing.get() }
        closeLibrary()

        val signOut = signOut()
        composeRule.waitUntilIdleLooper { signOut.isCompleted || AttachmentSaveSettlement.isSettling(ACCOUNT) }
        barrier.release()
        composeRule.runOnIdle { libraryShown = true }
        composeRule.waitUntilIdleLooper { signOut.isCompleted && actionsShown() == 1 }

        assertSignedOut(signOut)
        assertNothingPublishedOrReported()
        assertEquals("the partial entry is gone before the native sign-out", 1, deletedAtSignOut.get())
    }

    /** A message deleted or expired during the download is not saved, and the user is told. */
    @Test fun removingTheMessageDuringTheDownloadFailsTheSave() {
        tapSaveAndAwaitDownload()
        closeLibrary()
        AttachmentCachePublication.fenceMessagePublications(listOf(row.messageIdHex))

        fixture.calls.single().succeed(PAYLOAD)

        awaitOneFailureMessage()
        assertNull(provider.updatedValues)
    }

    /** Taps Save in the row's menu and waits until its download is held by the fixture. */
    private fun tapSaveAndAwaitDownload() {
        composeRule.onNodeWithContentDescription(text(R.string.shared_media_file_actions)).performClick()
        composeRule.onNodeWithText(text(R.string.shared_media_save)).performClick()
        composeRule.waitUntilIdleLooper { fixture.calls.isNotEmpty() }
        composeRule.waitForIdle()
    }

    /** Runs the app's real Sign out for the active account. */
    private fun signOut(): Deferred<SignOutCompletion?> {
        val main = CoroutineScope(Dispatchers.Main)
        return main.async { fixture.state.signOutActiveAccount() }
    }

    /** Checks that Sign out succeeded and left the account listed as signed out, as it does in the app. */
    private fun assertSignedOut(signOut: Deferred<SignOutCompletion?>) {
        assertEquals(SignOutCompletion.Complete, runBlocking { signOut.await() })
        assertEquals(listOf(true), fixture.state.accounts.map { it.signedOut })
    }

    /** Removes the whole library and clears its controller, as leaving Shared content does. */
    private fun closeLibrary() {
        composeRule.runOnIdle { libraryShown = false }
        composeRule.runOnIdle { controller.onCleared() }
    }

    /** Waits for the app's success notice and checks that it stands for exactly one published file. */
    private fun awaitOneSavedFileAndMessage() {
        composeRule.waitUntilIdleLooper { fixture.state.transientNotice != null }
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(R.string.shared_media_saved), fixture.state.transientNotice?.title)
            assertEquals("only one notice was ever published", 1L, fixture.state.transientNotice?.id)
            assertNull(fixture.state.toast)
        }
        assertEquals(1, provider.insertCount)
        assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deleteCount)
        assertArrayEquals(PAYLOAD, outputFile.readBytes())
    }

    /** Waits for the app's failure message and checks that no success or cancellation notice joined it. */
    private fun awaitOneFailureMessage() {
        composeRule.waitUntilIdleLooper { fixture.state.toast != null }
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(R.string.shared_media_save_failed), fixture.state.toast?.title)
            assertNull(fixture.state.transientNotice)
        }
    }

    /** Checks that a stopped save left no published file and no message. */
    private fun assertNothingPublishedOrReported() {
        composeRule.runOnIdle {
            assertNull(provider.updatedValues)
            assertNull(fixture.state.transientNotice)
            assertNull(fixture.state.toast)
        }
    }

    /** The create-document request the app sent last, if any. */
    private fun nextPicker(): Intent? =
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
            .peekNextStartedActivity()
            ?.takeIf { it.action == Intent.ACTION_CREATE_DOCUMENT }

    /** How many rows offer their file actions, which a row that is saving hides. */
    private fun actionsShown(): Int =
        composeRule
            .onAllNodesWithContentDescription(text(R.string.shared_media_file_actions))
            .fetchSemanticsNodes()
            .size

    /** Asserts that [count] rows offer their file actions. */
    private fun assertActionsShown(count: Int) {
        composeRule
            .onAllNodesWithContentDescription(text(R.string.shared_media_file_actions))
            .assertCountEquals(count)
    }

    /** The English text of [id]. */
    private fun text(id: Int): String = context.getString(id)

    private companion object {
        val ACCOUNT_HEX = "a0".repeat(32)
        val PAYLOAD = "%PDF-1.4 report".encodeToByteArray()
    }
}
