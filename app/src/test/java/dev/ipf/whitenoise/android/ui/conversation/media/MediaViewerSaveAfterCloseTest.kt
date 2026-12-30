package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.waitUntilIdleLooper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A Save tapped in the production media viewer belongs to the app: it publishes one photo and shows one message
 * after the viewer closes, and only retiring the account stops it. The gallery write is held part-way meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class MediaViewerSaveAfterCloseTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val barrier = MediaStoreWriteBarrier()
    private val writing = AtomicBoolean()
    private lateinit var outputFile: File
    private lateinit var provider: RecordingMediaProvider
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private var viewerShown by mutableStateOf(true)

    /** Opens the viewer on an own photo whose gallery write waits for the test. */
    @Before
    fun setUp() {
        outputFile = File.createTempFile("viewer-save", ".bin")
        provider = RecordingMediaProvider(outputFile, context.contentResolver)
        provider.onWrite = {
            writing.set(true)
            barrier.hold()
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        val photo = pngBytes()
        val reference =
            attachmentReference(
                ciphertextSha256 = "a".repeat(64),
                plaintextSha256 = "b".repeat(64),
                nonceHex = "c".repeat(24),
                fileName = "photo.png",
                mediaType = "image/png",
            )
        appState = emptyAppState()
        controller = ConversationController(appState = appState, initialGroup = group(GROUP_A))
        controller.retainedMediaUploads.put(
            "msg:$MESSAGE_ID",
            RetainedMediaUpload(listOf(PendingAttachment(photo, "image/png", "photo.png")), caption = null),
        )
        composeRule.setThemed {
            if (viewerShown) {
                FullScreenMediaViewer(
                    controller = controller,
                    appState = appState,
                    pages = listOf(MediaViewerPage(MESSAGE_ID, 0, reference, true, "sender", 1uL)),
                    startIndex = 0,
                    onDismiss = { viewerShown = false },
                    imageBytes = { photo },
                )
            }
        }
    }

    /** Releases a write a failed test left held and removes the private file. */
    @After
    fun tearDown() {
        barrier.release()
        controller.onCleared()
        ShadowContentResolver.reset()
        outputFile.delete()
    }

    /** Closing the viewer mid-save still publishes one photo, and the app shows the one message. */
    @Test fun aSaveFinishesAfterTheViewerCloses() {
        tapSave()
        awaitWriting()
        closeViewer()
        composeRule.runOnIdle { controller.onCleared() }

        barrier.release()

        awaitAppMessage()
        assertOnePublishedPhoto()
    }

    /** Reopening the viewer and tapping Save again during the save makes no second copy or message. */
    @Test fun aSecondTapInAReopenedViewerMakesNoSecondCopy() {
        tapSave()
        awaitWriting()
        closeViewer()
        composeRule.runOnIdle { viewerShown = true }
        tapSave()
        composeRule.waitForIdle()
        closeViewer()

        barrier.release()

        awaitAppMessage()
        assertOnePublishedPhoto()
    }

    /** A viewer that is still open shows the result itself, so the app adds no second message. */
    @Test fun anOpenViewerShowsTheOnlyMessage() {
        tapSave()
        awaitWriting()

        barrier.release()

        composeRule.waitUntilIdleLooper {
            composeRule.onAllNodesWithText(text(R.string.media_saved)).fetchSemanticsNodes().size == 1
        }
        composeRule.runOnIdle {
            assertNull(appState.transientNotice)
            assertNull(appState.toast)
        }
        assertOnePublishedPhoto()
    }

    /** Sign Out & Wipe settles a closed viewer's save: the partial entry goes and nothing is reported. */
    @Test fun wipingTheAccountStopsAClosedViewersSave() {
        tapSave()
        awaitWriting()
        closeViewer()

        var deletedWhenSettled = 0
        val wipe =
            CoroutineScope(Dispatchers.Default).launch {
                holdAttachmentSaves(ACCOUNT_REF) { deletedWhenSettled = provider.deleteCount }
            }
        composeRule.waitUntilIdleLooper { AttachmentSaveSettlement.isSettling(ACCOUNT_REF) }
        barrier.release()
        composeRule.waitUntilIdleLooper { wipe.isCompleted }

        assertEquals("the partial entry is gone before the wipe goes on", 1, deletedWhenSettled)
        composeRule.runOnIdle {
            assertNull("the entry must never be published", provider.updatedValues)
            assertNull(appState.transientNotice)
            assertNull(appState.toast)
        }
    }

    /** Taps Save in the viewer's overflow menu. */
    private fun tapSave() {
        composeRule.onNodeWithContentDescription(text(R.string.more_options)).performClick()
        composeRule.onNodeWithText(text(R.string.media_save)).performClick()
    }

    /** Waits until the gallery write is held. */
    private fun awaitWriting() = composeRule.waitUntilIdleLooper { writing.get() }

    /** Removes the viewer, as closing it does once its exit ends. */
    private fun closeViewer() {
        composeRule.runOnIdle { viewerShown = false }
        composeRule.waitForIdle()
    }

    /** Waits for the app's success notice and checks that it is the only one. */
    private fun awaitAppMessage() {
        composeRule.waitUntilIdleLooper { appState.transientNotice != null }
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(R.string.media_saved), appState.transientNotice?.title)
            assertEquals("only one notice was ever published", 1L, appState.transientNotice?.id)
            assertNull(appState.toast)
        }
    }

    /** Checks that exactly one gallery entry was created and published. */
    private fun assertOnePublishedPhoto() {
        assertEquals(1, provider.insertCount)
        assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deleteCount)
        assertTrue(outputFile.length() > 0L)
    }

    /** A small encoded photo. */
    private fun pngBytes(): ByteArray =
        ByteArrayOutputStream().use { output ->
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, output)
            output.toByteArray()
        }

    /** The English text of [id]. */
    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val MESSAGE_ID = "own-photo"
    }
}
