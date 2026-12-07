@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.attachmentFilePresentationState
import dev.ipf.whitenoise.android.ui.conversation.media.MediaFileBubbleContent
import dev.ipf.whitenoise.android.ui.conversation.media.resolveAttachmentPresentation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h1400dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentProgressScreenshotTest : MessageBubbleFileAttachmentFixtures() {
    @get:Rule
    val composeRule = createComposeRule(effectContext = UnconfinedTestDispatcher())

    /** Checks real bytes, phase semantics and unconfirmed cancellation on narrow light-theme cards. */
    @Test
    fun progressLight() = captureProgress("light")

    /** Dark rendering uses the same fixed 48dp controls and localized phase descriptions. */
    @Test
    fun progressDark() = captureProgress("dark", dark = true)

    /** Large type remains bounded within the existing card chrome on a narrow RTL surface. */
    @Test
    fun progressLargeRtl() = captureProgress("large-rtl", rtl = true, fontScale = 1.6f)

    /** The same large RTL states remain readable in dark mode. */
    @Test
    fun progressDarkLargeRtl() = captureProgress("dark-large-rtl", dark = true, rtl = true, fontScale = 1.6f)

    /** Setting-cleaned media invites downloading it again without claiming an active, cancellable download. */
    @Test
    fun settingCleanedFileDescribesUnavailabilityWithoutProgress() {
        val reference = fileReference("cleaned.pdf", "application/pdf")
        val progress =
            NativeAttachmentProgress(AttachmentTransferStateFfi.CLEANED_BY_SETTING, 1u, 4uL, 8uL, null, "body")
        val host =
            attachmentFilePresentationState(AttachmentTransferState.Remote, progress, AttachmentCancellationState.None)
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaFileBubbleContent(
                    reference,
                    resolveAttachmentPresentation(reference.mediaType, reference.fileName),
                    host,
                    nativeProgress = progress,
                    onCancelTransfer = { error("A setting-cleaned body has no active transfer to cancel") },
                )
            }
        }
        val removed = "Removed from this device. Tap to download again"
        composeRule.onNodeWithText(removed).assertExists()
        composeRule.onNodeWithContentDescription(removed).assertHasNoClickAction()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(0)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(0)
    }

    /** Produces phase-specific cards; cancellation acknowledgement is independent of body completion. */
    private fun captureProgress(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale) {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) { ProgressGallery() }
            }
        }
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(1)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(5)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0f, 0f..1f))).assertCountEquals(0)
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithText("\u20684.0 MB\u2069 received").assertExists()
        composeRule.onNodeWithText("Download blocked by policy").assertExists()
        composeRule.onAllNodesWithText("Attachment unavailable").assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription("Attachment unavailable").assertCountEquals(1)
        composeRule.onNodeWithText("Removed from this device. Tap to download again").assertExists()
        composeRule.onNodeWithText("Preparing attachment").assertExists()
        composeRule.onNodeWithContentDescription("Cancelling download").assertExists()
        composeRule.onNodeWithContentDescription("Could not confirm cancellation").assertExists()
        composeRule.onNodeWithText("Download cancelled. Tap to download again").assertExists()
        composeRule.onAllNodesWithContentDescription("Download cancelled. Tap to download again").assertCountEquals(1)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment-progress-$name.png")
    }

    /** Renders native phases alongside separate cancellation acknowledgements. */
    @Composable
    private fun ProgressGallery() {
        val phases =
            listOf(
                AttachmentTransferStateFfi.QUEUED,
                AttachmentTransferStateFfi.DOWNLOADING,
                AttachmentTransferStateFfi.DOWNLOADING,
                AttachmentTransferStateFfi.RETRY_SCHEDULED,
                AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
                AttachmentTransferStateFfi.DECRYPTING,
                AttachmentTransferStateFfi.PAUSED,
                AttachmentTransferStateFfi.READY,
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                AttachmentTransferStateFfi.UNAVAILABLE,
                AttachmentTransferStateFfi.CLEANED_BY_SETTING,
            )
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(8.dp)) {
            phases.forEachIndexed { index, phase ->
                val reference = fileReference("attachment-$index.pdf", "application/pdf")
                val progress =
                    NativeAttachmentProgress(
                        phase,
                        1u,
                        4_000_000uL,
                        8_000_000uL.takeUnless { index == 2 },
                        null,
                        "body",
                    )
                val host =
                    if (phase == AttachmentTransferStateFfi.READY) {
                        AttachmentTransferState.Available
                    } else {
                        attachmentFilePresentationState(
                            AttachmentTransferState.Remote,
                            progress,
                            AttachmentCancellationState.None,
                        )
                    }
                MediaFileBubbleContent(
                    reference,
                    resolveAttachmentPresentation(reference.mediaType, reference.fileName),
                    host,
                    nativeProgress = progress,
                    openPending = phase == AttachmentTransferStateFfi.READY,
                    onCancelTransfer = {},
                )
            }
            val cancelled = fileReference("cancelled.pdf", "application/pdf")
            MediaFileBubbleContent(
                cancelled,
                resolveAttachmentPresentation(cancelled.mediaType, cancelled.fileName),
                AttachmentTransferState.Cancelled,
            )
            CancellationGallery()
        }
    }

    /** Cancellation remains pending until native acknowledgement, and failure keeps an explicit Retry. */
    @Composable
    private fun CancellationGallery() {
        listOf(
            AttachmentCancellationState.Pending,
            AttachmentCancellationState.Unconfirmed,
        ).forEach { cancellation ->
            val reference = fileReference("cancel.pdf", "application/pdf")
            MediaFileBubbleContent(
                reference,
                resolveAttachmentPresentation(reference.mediaType, reference.fileName),
                if (cancellation ==
                    AttachmentCancellationState.Pending
                ) {
                    AttachmentTransferState.Downloading
                } else {
                    AttachmentTransferState.Failed
                },
                cancellationState = cancellation,
                onCancelTransfer = {},
            )
        }
    }
}
