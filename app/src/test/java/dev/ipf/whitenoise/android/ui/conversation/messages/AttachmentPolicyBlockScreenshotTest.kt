package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.ui.conversation.media.MediaFileBubbleContent
import dev.ipf.whitenoise.android.ui.conversation.media.TileTransfer
import dev.ipf.whitenoise.android.ui.conversation.media.TileTransferControl
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceAttachmentContent
import dev.ipf.whitenoise.android.ui.conversation.media.resolveAttachmentPresentation
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pins `UNTRUSTED_HOST` ("External server") and `SIZE_LIMIT` ("Large file") automatic download policy-block states
 * (#5642) across single-image tiles, album grid tiles, file cards, and voice rows in light, dark, and large-RTL
 * layouts.
 */
@Config(qualifiers = "en-rUS-w320dp-h1400dp-mdpi")
class AttachmentPolicyBlockScreenshotTest : MessageBubbleV2ScreenshotTest() {
    /** Light theme renders calm download arrows with compact captions and full TalkBack descriptions. */
    @Test fun policyBlockLight() = capture("light")

    /** Dark theme keeps calm contrast on tiles, file cards, and voice controls without error styling. */
    @Test fun policyBlockDark() = capture("dark", dark = true)

    /** Large right-to-left text stays bounded inside the tile caption pill and narrow file metadata row. */
    @Test fun policyBlockLargeRtl() = capture("large-rtl", rtl = true, fontScale = 1.6f)

    /** Dark large right-to-left layout preserves legibility across all four surfaces. */
    @Test fun policyBlockDarkLargeRtl() = capture("dark-large-rtl", dark = true, rtl = true, fontScale = 1.6f)

    /** Renders both policy-block reasons across every attachment surface, asserts copy, and captures the baseline. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, fontScale = fontScale, rtl = rtl) { Gallery() }
        }
        composeRule.onAllNodesWithText("External server").assertCountEquals(2)
        composeRule.onAllNodesWithText("Large file").assertCountEquals(2)
        composeRule
            .onAllNodesWithContentDescription("Hosted on an external server. Tap to download.")
            .assertCountEquals(4)
        composeRule
            .onAllNodesWithContentDescription("File exceeds automatic download limit. Tap to download.")
            .assertCountEquals(4)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment-policy-block-$name.png")
    }

    /** Renders the `UNTRUSTED_HOST` and `SIZE_LIMIT` sections stacked in one gallery. */
    @Composable
    private fun Gallery() {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(8.dp),
        ) {
            PolicyBlockSection(PolicyBlockReasonFfi.UNTRUSTED_HOST, "external-photo.pdf")
            PolicyBlockSection(PolicyBlockReasonFfi.SIZE_LIMIT, "large-archive.zip")
        }
    }

    /** Renders one policy-block reason across file card, captioned single tile, compact grid tile, and voice row. */
    @Composable
    private fun PolicyBlockSection(
        reason: PolicyBlockReasonFfi,
        fileName: String,
    ) {
        val transfer =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                idleRemoteReady = true,
                localPolicyBlockReason = reason,
                onCancel = {},
            )
        val mime = if (fileName.endsWith(".pdf")) "application/pdf" else "application/zip"
        val reference = fileReference(fileName, mime)
        MediaFileBubbleContent(
            reference = reference,
            presentation = resolveAttachmentPresentation(reference.mediaType, reference.fileName),
            transferState = AttachmentTransferState.Remote,
            policyBlockReason = reason,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(width = 190.dp, height = 110.dp).background(PLACEHOLDER),
            ) {
                TileTransferControl(transfer, onRetry = {}, showCaption = true, onDownloadOnce = {})
            }
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(80.dp).background(PLACEHOLDER)) {
                TileTransferControl(transfer, onRetry = {}, onDownloadOnce = {})
            }
        }
        VoiceAttachmentContent(
            loading = false,
            failed = false,
            startDownload = false,
            localFileAvailable = false,
            isPlaying = false,
            isPaused = false,
            activePositionMs = 0,
            activeDurationMs = 0,
            totalDurationMs = 0,
            progressFraction = 0f,
            outgoing = false,
            onLongPress = {},
            onActionClick = {},
            transfer = transfer,
        )
    }

    private companion object {
        val PLACEHOLDER = Color(0xFF6B7A8F)
    }
}
