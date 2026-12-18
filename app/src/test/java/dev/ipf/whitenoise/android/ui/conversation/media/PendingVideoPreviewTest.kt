package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A video keeps a video's presentation while it is being sent (#2732).
 *
 * The optimistic bubble used to route every non-image attachment — the video included — to a generic
 * file pill, so a send replaced the preview the composer had just shown with file details. These
 * cases pin the classification, the per-tile treatment and the document/visual split instead.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class PendingVideoPreviewTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A queued video is visual media; only genuine documents are not. */
    @Test
    fun pendingClassificationSeparatesVisualMediaFromDocuments() {
        assertTrue(video().isPendingVideo)
        assertTrue(video().isPendingVisualMedia)
        assertTrue(image().isPendingVisualMedia)
        assertFalse(image().isPendingVideo)
        assertFalse(document().isPendingVisualMedia)
        assertFalse(document().isPendingVideo)
    }

    @Test
    fun pendingSingleVideoKeepsAVideoBubbleWithItsStatus() {
        render(listOf(video()))
        composeRule.onNodeWithTag(PENDING_VIDEO_FALLBACK_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.media_uploading)).assertExists()
        composeRule.onNodeWithText(VIDEO_NAME).assertExists()
        composeRule.onNodeWithText(VIDEO_DIMENSIONS).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.media_upload_failed)).assertDoesNotExist()
    }

    @Test
    fun failedSingleVideoOffersRetryOverTheVideoTreatment() {
        var retried = 0
        render(listOf(video()), failed = true, onRetry = { retried++ })
        composeRule.onNodeWithTag(PENDING_VIDEO_FALLBACK_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.media_upload_failed)).assertExists()
        composeRule.onNodeWithContentDescription(context.getString(R.string.retry)).performClick()
        assertEquals(1, retried)
    }

    @Test
    fun videoOnlyAlbumBadgesEveryTile() {
        render(listOf(video("one.mp4"), video("two.mp4"), video("three.mp4")))
        composeRule.onAllNodesWithTag(PENDING_VIDEO_BADGE_TAG, useUnmergedTree = true).assertCountEquals(3)
    }

    @Test
    fun mixedImageAndVideoAlbumBadgesOnlyItsVideos() {
        render(listOf(image("photo.jpg"), video("clip.mp4")))
        composeRule.onAllNodesWithTag(PENDING_VIDEO_BADGE_TAG, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun overflowChipStillShowsOnAnUndecodedVideoTile() {
        render((1..6).map { video("clip-$it.mp4") })
        composeRule.onNodeWithText("+1").assertExists()
    }

    @Test
    fun documentsBesideVisualMediaStayFilePills() {
        render(listOf(video(), document()))
        composeRule.onNodeWithTag(PENDING_VIDEO_FALLBACK_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText(DOCUMENT_NAME).assertExists()
    }

    /** A document sent on its own is unchanged: a file pill, with no visual bubble above it. */
    @Test
    fun documentOnlySendKeepsItsFilePillAlone() {
        render(listOf(document()))
        composeRule.onNodeWithText(DOCUMENT_NAME).assertExists()
        composeRule.onNodeWithTag(PENDING_VIDEO_FALLBACK_TAG, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag(PENDING_VIDEO_BADGE_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    /** Bytes that carry no decodable video yield an empty frame instead of throwing. */
    @Test
    fun posterExtractionFailsClosedOnUndecodableBytes() {
        assertNull(pendingVideoPosterFrame(ByteArray(0), extractPoster = true).bitmap)
        assertEquals(0L, pendingVideoPosterFrame(ByteArray(0), extractPoster = true).durationMs)
        assertNull(pendingVideoPosterFrame(byteArrayOf(1, 2, 3, 4), extractPoster = true).bitmap)
    }

    /** Compare the staged video label with the pending bubble before a poster frame is available. */
    @Test
    fun stagedCompositionAndOptimisticBubbleShareTheirVideoTreatment() {
        composeRule.setThemed(darkTheme = false) {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxWidth().testTag(TRANSITION_TAG)) {
                    ComposerAttachmentShelfCard(
                        label = "Video",
                        kind = ComposerAttachmentCardKind.Visual,
                        video = true,
                        bitmap = null,
                        onPreview = {},
                        onRemove = {},
                    )
                    MediaPendingPlaceholder(pendingAttachments = listOf(video()), failed = false, showStatus = true)
                }
            }
        }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(TRANSITION_TAG)
            .captureRoboImage("src/test/snapshots/conversation_pending_video_transition_light.png")
    }

    @Test
    fun longPendingVideoNameEndsInAnEllipsis() {
        render(listOf(video(LONG_VIDEO_NAME)))
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(LONG_VIDEO_NAME, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().isLineEllipsized(0))
        composeRule
            .onNodeWithTag(PENDING_VIDEO_FALLBACK_TAG, useUnmergedTree = true)
            .captureRoboImage("src/test/snapshots/conversation_pending_video_long_name_light.png")
    }

    /** Composes the optimistic placeholder for [attachments]. */
    private fun render(
        attachments: List<PendingAttachment>,
        failed: Boolean = false,
        onRetry: (() -> Unit)? = null,
    ) {
        composeRule.setThemed {
            MediaPendingPlaceholder(
                pendingAttachments = attachments,
                failed = failed,
                onRetry = onRetry,
                showStatus = true,
                status = if (failed) MessageStatus.Failed else MessageStatus.Pending,
            )
        }
        composeRule.waitForIdle()
    }

    private fun video(fileName: String = VIDEO_NAME) =
        PendingAttachment(
            plaintextBytes = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112),
            mediaType = "video/mp4",
            fileName = fileName,
            dim = VIDEO_DIMENSIONS,
        )

    private fun image(fileName: String = "photo.jpg") =
        PendingAttachment(
            plaintextBytes = byteArrayOf(1, 2, 3, 4),
            mediaType = "image/jpeg",
            fileName = fileName,
            dim = "1920x1080",
        )

    private fun document() =
        PendingAttachment(
            plaintextBytes = byteArrayOf(5, 6, 7, 8),
            mediaType = "application/pdf",
            fileName = DOCUMENT_NAME,
        )

    private companion object {
        const val VIDEO_NAME = "clip.mp4"
        const val LONG_VIDEO_NAME = "family-reunion-at-the-lake-house-summer-2026-full-length-edit.mp4"
        const val VIDEO_DIMENSIONS = "1280x720"
        const val DOCUMENT_NAME = "notes.pdf"
        const val TRANSITION_TAG = "conversation.pending.video.transition"
    }
}
