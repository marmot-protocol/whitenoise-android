package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.attachmentFilePresentationState
import dev.ipf.whitenoise.android.ui.conversation.media.MediaFileBubbleContent
import dev.ipf.whitenoise.android.ui.conversation.media.afterUserCancellation
import dev.ipf.whitenoise.android.ui.conversation.media.resolveAttachmentPresentation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertSame
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w320dp-h1400dp-mdpi")
class AttachmentProgressScreenshotTest : MessageBubbleV2ScreenshotTest() {
    /** Checks real bytes, phase semantics and unconfirmed cancellation on narrow light-theme cards. */
    @Test fun progressLight() = captureProgress("light")

    /** Dark rendering uses the same fixed 48dp controls and localized phase descriptions. */
    @Test fun progressDark() = captureProgress("dark", dark = true)

    /** Large type remains bounded within the existing card chrome on a narrow RTL surface. */
    @Test fun progressLargeRtl() = captureProgress("large-rtl", rtl = true, fontScale = 1.6f)

    /** The same large RTL states remain readable in dark mode. */
    @Test fun progressDarkLargeRtl() = captureProgress("dark-large-rtl", dark = true, rtl = true, fontScale = 1.6f)

    /** A refused Retry shows its own recovery label and glyph even while native reports the old attempt. */
    @Test
    fun refusedRetryShowsRecoveryAfterCancel() {
        composeRule.setContent {
            ShotsTheme {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(8.dp)) {
                    RefusedRetryCard(
                        "retry.pdf",
                        AttachmentTransferState.Failed,
                        NativeAttachmentProgress(AttachmentTransferStateFfi.CANCELLED, 1u, 4uL, 8uL, null, "body"),
                    )
                    RefusedRetryCard(
                        "storage.pdf",
                        AttachmentTransferState.StorageBlocked,
                        NativeAttachmentProgress(AttachmentTransferStateFfi.DOWNLOADING, 1u, 4uL, 8uL, null, "body"),
                    )
                }
            }
        }
        composeRule.onNodeWithText("Tap to retry").assertExists()
        composeRule.onNodeWithContentDescription("Tap to retry").assertExists()
        composeRule.onNodeWithText("Not enough storage").assertExists()
        composeRule.onNodeWithContentDescription("Not enough storage. Free up space, then tap to retry.").assertExists()
        composeRule.onNodeWithText("Cancel failed").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Could not confirm cancellation").assertDoesNotExist()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(0)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment-progress-refused-retry.png")
    }

    /** A storage-parked Retry keeps its error for old progress, then shows the readmitted body and its outcome. */
    @Test
    fun refusedRetryShowsResumedNativeProgressAndLaterFailure() {
        val old = NativeAttachmentProgress(AttachmentTransferStateFfi.DOWNLOADING, 1u, 0uL, 8_000_000uL, null, "body")
        val observed = mutableStateOf(old.copy(received = 1_000_000uL))
        val cancel =
            SemanticsMatcher("has the Cancel download action") {
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "Cancel download"
            }
        composeRule.setContent {
            ShotsTheme {
                RefusedRetryCard(
                    "storage.pdf",
                    AttachmentTransferState.StorageBlocked,
                    observed.value,
                    beforeRetry = old,
                )
            }
        }
        composeRule.onNodeWithText("Not enough storage").assertExists()
        composeRule.onNode(cancel).assertDoesNotExist()
        composeRule.runOnIdle {
            observed.value = old.copy(phase = AttachmentTransferStateFfi.STORAGE_BLOCKED)
        }
        composeRule.onNodeWithText("Not enough storage").assertExists()
        composeRule.runOnIdle {
            observed.value = old.copy(attempt = 2u, received = 4_000_000uL)
        }
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNode(cancel).assertExists()
        composeRule.runOnIdle {
            observed.value = observed.value.copy(phase = AttachmentTransferStateFfi.FAILED)
        }
        composeRule.onNodeWithText("Tap to retry").assertExists()
        composeRule.onNodeWithText("Not enough storage").assertDoesNotExist()
        composeRule.onNode(cancel).assertDoesNotExist()
    }

    /** A Retry can start a new body even when the follow-up native status read fails. */
    @Test
    fun newBodyProgressRemainsVisibleAfterRetrySnapshotFailure() {
        val before = NativeAttachmentProgress(AttachmentTransferStateFfi.CANCELLED, 1u, 0uL, null, null, "body")
        val active = before.copy(phase = AttachmentTransferStateFfi.DOWNLOADING, attempt = 2u, received = 100uL)
        assertSame(active, active.afterUserCancellation(AttachmentTransferState.Failed, before))
    }

    /** Renders the file card on the same host/native state projection as its production caller. */
    @Composable
    private fun RefusedRetryCard(
        fileName: String,
        host: AttachmentTransferState,
        observed: NativeAttachmentProgress,
        beforeRetry: NativeAttachmentProgress = observed,
    ) {
        val reference = fileReference(fileName, "application/pdf")
        val progress = observed.afterUserCancellation(host, beforeRetry)
        val cancellation = AttachmentCancellationState.None
        MediaFileBubbleContent(
            reference,
            resolveAttachmentPresentation(reference.mediaType, reference.fileName),
            attachmentFilePresentationState(host, progress, cancellation),
            nativeProgress = progress,
            cancellationState = cancellation,
            onCancelTransfer = {},
        )
    }

    /** Setting-cleaned media invites downloading it again without claiming an active, cancellable download. */
    @Test fun settingCleanedFileDescribesUnavailabilityWithoutProgress() {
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
        composeRule.onNodeWithText("Removed").assertExists()
        composeRule.onNodeWithText(removed).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(removed).assertHasNoClickAction()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(0)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(0)
    }

    private fun captureProgress(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, fontScale = fontScale, rtl = rtl) { ProgressGallery() }
        }
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(1)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(5)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0f, 0f..1f))).assertCountEquals(0)
        composeRule.onNodeWithText("Queued").assertExists()
        composeRule.onNodeWithText("Queued for download").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Queued for download").assertExists()
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithText("\u20684.0 MB\u2069 received").assertExists()
        composeRule.onNodeWithText("Retrying").assertExists()
        composeRule.onNodeWithText("Paused").assertExists()
        composeRule.onAllNodesWithText("Downloading").assertCountEquals(2)
        composeRule.onNodeWithText("Opening").assertExists()
        composeRule.onNodeWithText("Download blocked by policy").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Download blocked by policy").assertExists()
        composeRule.onAllNodesWithText("Unavailable").assertCountEquals(1)
        composeRule.onAllNodesWithContentDescription("Attachment unavailable").assertCountEquals(1)
        composeRule.onNodeWithText("Removed").assertExists()
        composeRule.onNodeWithContentDescription("Removed from this device. Tap to download again").assertExists()
        composeRule.onNodeWithText("Cancelling").assertExists()
        composeRule.onNodeWithContentDescription("Cancelling download").assertExists()
        composeRule.onNodeWithText("Cancel failed").assertExists()
        composeRule.onNodeWithContentDescription("Could not confirm cancellation").assertExists()
        composeRule.onNodeWithText("Download cancelled. Tap to download again").assertDoesNotExist()
        composeRule.onAllNodesWithContentDescription("Download cancelled. Tap to download again").assertCountEquals(1)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment-progress-$name.png")
    }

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
            AttachmentCancellationState.Pending to AttachmentTransferState.Downloading,
            AttachmentCancellationState.Unconfirmed to AttachmentTransferState.Failed,
        ).forEach { (cancellation, transfer) ->
            val reference = fileReference("cancel.pdf", "application/pdf")
            MediaFileBubbleContent(
                reference,
                resolveAttachmentPresentation(reference.mediaType, reference.fileName),
                transfer,
                cancellationState = cancellation,
                onCancelTransfer = {},
            )
        }
    }
}
