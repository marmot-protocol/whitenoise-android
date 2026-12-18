package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.AnimationSourceFixtures.gif
import dev.ipf.whitenoise.android.media.editor.DraftPreparedPhoto
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.preparedPhotoPreviews
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * A staged GIF that content admission refuses ends on a stable media label, never a spinner that cannot
 * finish, and stays removable from the send through its include checkbox.
 */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerRefusedPreviewTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Writes [bytes] into the cache under [name] and returns its file Uri. */
    private fun stage(
        name: String,
        bytes: ByteArray,
    ): Uri = Uri.fromFile(File(context.cacheDir, name).also { it.writeBytes(bytes) })

    /** Show one staged item with the provider's metadata and the real preview controls. */
    private fun renderPager(
        uri: Uri,
        isVideo: Boolean = false,
        preparedMedia: Map<String, DraftPreparedPhoto> = emptyMap(),
        onIncludedChange: (String, Boolean) -> Unit = { _, _ -> },
    ) {
        val isGif = uri.lastPathSegment?.endsWith(".gif") == true
        val item = StagedPreviewItem.Media(PendingMediaSlot("refused-slot", uri))
        composeRule.setThemed {
            Surface {
                MediaPreviewPager(
                    items = listOf(item),
                    pagerState = rememberPagerState { 1 },
                    metadata = mapOf(uri to LocalPreviewMetadata(isVideo, displayName = null, isGif = isGif)),
                    prepared = preparedPhotoPreviews(emptyMap(), preparedMedia),
                    preparedMedia = preparedMedia,
                    excluded = emptySet(),
                    onIncludedChange = onIncludedChange,
                    onDismiss = {},
                )
            }
        }
    }

    /** Wait for the fallback text that replaces the loading indicator when a decode fails. */
    private fun awaitMediaLabel(label: String) {
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private val progressIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    private fun progressNodes() = composeRule.onAllNodes(progressIndicator)

    /** A GIF declaring a canvas past the admission limit shows the photo label and no progress indicator. */
    @Test
    fun refusedGifShowsThePhotoLabelInsteadOfASpinner() {
        renderPager(stage("oversized-canvas.gif", gif(width = 5000, height = 5000)))
        awaitMediaLabel("Photo")
        composeRule.onNodeWithText("oversized-canvas.gif").assertDoesNotExist()
        progressNodes().assertCountEquals(0)
    }

    /** A truncated GIF is refused the same way and its include checkbox still works. */
    @Test
    fun refusedGifStaysRemovableFromTheSend() {
        val whole = gif()
        val changes = mutableListOf<Pair<String, Boolean>>()
        renderPager(
            stage("truncated.gif", whole.copyOf(whole.size - 6)),
            onIncludedChange = { key, included -> changes += key to included },
        )
        awaitMediaLabel("Photo")
        composeRule
            .onNodeWithTag("conversation.media.inclusion.target")
            .assertContentDescriptionEquals("Photo")
            .performClick()
        assertEquals(listOf("media:refused-slot" to false), changes)
        progressNodes().assertCountEquals(0)
    }

    /** The restored slot still identifies a video when the picker no longer reports a MIME type. */
    @Test
    fun restoredVideoUsesSavedTypeForTheFallbackAndInclusionControl() {
        val video = ComposerDocumentReaderTest.prepared("video/mp4", "clip.mp4")
        renderPager(Uri.parse("content://expired-picker/clip"), preparedMedia = mapOf("refused-slot" to video))
        awaitMediaLabel("Video")
        composeRule.onNodeWithText("Photo").assertDoesNotExist()
        composeRule.onNodeWithTag("conversation.media.inclusion.target").assertContentDescriptionEquals("Video")
    }

    /** File-backed drafts retain a type even though they have no inline bytes for the preview decoder. */
    @Test
    fun fileBackedVideoKeepsItsLabelAndCheckboxWhenPickerAccessExpires() {
        val staged = ComposerDocumentReaderTest.prepared("video/mp4", "clip.mp4")
        val video =
            staged.copy(
                attachment = staged.attachment.copy(plaintext = ByteArray(0)),
                restoredFromNative = true,
                storedBytes = 4096L,
            )
        val drafts = mapOf("refused-slot" to video)
        assertTrue(preparedPhotoPreviews(emptyMap(), drafts).isEmpty())
        renderPager(Uri.parse("content://expired-picker/clip"), preparedMedia = drafts)
        awaitMediaLabel("Video")
        composeRule.onNodeWithText("Photo").assertDoesNotExist()
        composeRule.onNodeWithTag("conversation.media.inclusion.target").assertContentDescriptionEquals("Video")
    }

    /** Unsupported video sources still use their media type for both the fallback and checkbox. */
    @Test
    fun unsupportedVideoUsesVideoLabel() {
        renderPager(Uri.parse("https://example.invalid/1000012345"), isVideo = true)
        composeRule.onNodeWithText("Video").assertExists()
        composeRule.onNodeWithText("1000012345").assertDoesNotExist()
        composeRule.onNodeWithTag("conversation.media.inclusion.target").assertContentDescriptionEquals("Video")
    }

    /** An unreadable source also shows the photo label, not a permanent spinner. */
    @Test
    fun missingSourceShowsThePhotoLabelInsteadOfASpinner() {
        renderPager(Uri.fromFile(File(context.cacheDir, "gone.gif").also { it.delete() }))
        awaitMediaLabel("Photo")
        composeRule.onNodeWithText("gone.gif").assertDoesNotExist()
        progressNodes().assertCountEquals(0)
    }
}
