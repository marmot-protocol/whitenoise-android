package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileTransferProgressFfi
import dev.ipf.whitenoise.android.state.FileUploadPhase
import dev.ipf.whitenoise.android.state.FileUploadProgress
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.toUploadProgress
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOpenRequest
import dev.ipf.whitenoise.android.ui.conversation.media.MediaPendingPlaceholder
import dev.ipf.whitenoise.android.ui.conversation.media.MediaVideoBubble
import dev.ipf.whitenoise.android.ui.conversation.media.MediaVideoGridTile
import dev.ipf.whitenoise.android.ui.conversation.media.MediaVisualGridBubble
import dev.ipf.whitenoise.android.ui.conversation.media.PendingFilePill
import dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import dev.ipf.whitenoise.android.ui.conversation.media.VideoUploadIndicator
import dev.ipf.whitenoise.android.ui.conversation.media.VideoViewerFileResolver
import dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument
import dev.ipf.whitenoise.android.ui.conversation.media.rememberPendingUploadProgress
import dev.ipf.whitenoise.android.ui.conversation.media.ringFraction
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentOpenTestTag
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val MB = 1_000_000L
private const val FILE_BYTES = 8 * MB
private val halfUploaded get() = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 4_000_000uL, 8_000_000uL, 1u)
private val finishing = FileUploadProgress(FileUploadPhase.FINISHING, 0L, 0L, 0u)

@Config(qualifiers = "en-rUS-w320dp-h1100dp-mdpi")
class PendingUploadProgressScreenshotTest : MessageBubbleV2ControllerScreenshotTest() {
    @get:Rule val temporary = TemporaryFolder()

    private val stagedSources = mutableListOf<StagedUploadSource>()

    /** Releases any staged upload files after the controller is cleared. */
    override fun onTearDown() = stagedSources.forEach(StagedUploadSource::close)

    /** Each upload step names its bytes on a light card, and a failed card drops them for Retry. */
    @Test fun uploadStepsLight() = captureSteps("light")

    /** The same steps stay readable in dark mode. */
    @Test fun uploadStepsDark() = captureSteps("dark", dark = true)

    /** Large type keeps the step and bytes inside the card on a narrow RTL surface. */
    @Test fun uploadStepsLargeRtl() = captureSteps("large-rtl", rtl = true, fontScale = 1.6f)

    /** The same large RTL steps stay readable in dark mode. */
    @Test fun uploadStepsDarkLargeRtl() = captureSteps("dark-large-rtl", dark = true, rtl = true, fontScale = 1.6f)

    /** Reusing a bubble for another transfer must not render the old bytes for even one frame. */
    @Test fun reusedProgressReaderStartsWithTheNewUploadsValue() {
        val first = queueFileBacked(stagedVideo())
        val second = queueFileBacked(stagedVideo())
        retainedUpload(first).reportTransferProgress(halfUploaded)
        val selected = mutableStateOf(first)
        val frames = mutableListOf<FileUploadProgress?>()
        composeRule.setContent {
            val id = selected.value.record.messageIdHex
            val value = rememberPendingUploadProgress(controller, id, active = true)()
            SideEffect { frames.add(value) }
        }
        composeRule.runOnIdle {
            assertEquals(halfUploaded.toUploadProgress(), frames.last())
            frames.clear()
            selected.value = second
        }
        composeRule.runOnIdle {
            assertEquals(listOf<FileUploadProgress?>(null), frames.distinct())
        }
    }

    /**
     * Through the real bubble and controller, a pending single-file send shows the bytes its retained
     * upload reports, and a failed send shows Retry without them.
     */
    @Test fun realBubbleFollowsTheRetainedUploadUntilItFails() {
        val pending = queueFileBacked(stagedFile("application/pdf", "report.pdf", dim = null))
        val retained = retainedUpload(pending)
        retained.reportTransferProgress(halfUploaded)
        val bubble = mutableStateOf(pending)
        composeRule.setContent { WhiteNoiseTheme { Box(Modifier.fillMaxSize()) { Bubble(bubble.value) } } }
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithContentDescription("Uploading \u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        retained.reportTransferProgress(halfUploaded.copy(phaseBytes = 8_000_000uL))
        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(1f, 0f..1f))).assertExists()
        retained.reportTransferProgress(MediaFileTransferProgressFfi(FileUploadPhase.RETRYING, 0uL, 0uL, 1u))
        composeRule.onNodeWithText("Retrying").assertExists()
        composeRule.onNodeWithContentDescription("Retrying").assertExists()
        retained.reportTransferProgress(halfUploaded.copy(phaseBytes = 0uL, attempt = 2u))
        composeRule.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(0f, 0f..1f))).assertExists()
        composeRule.runOnIdle {
            retained.clearTransferProgress()
            bubble.value = pending.copy(status = MessageStatus.Failed)
        }
        composeRule.onAllNodesWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Tap to retry").assertExists()
    }

    /** Through the real bubble, a pending single large video's play ring speaks the bytes its upload reports. */
    @Test fun realVideoBubbleFollowsTheRetainedUpload() {
        val pending = queueFileBacked(stagedFile("video/mp4", "clip.mp4", dim = "1280x720"))
        retainedUpload(pending).reportTransferProgress(halfUploaded)
        composeRule.setContent { WhiteNoiseTheme { Box(Modifier.fillMaxSize()) { Bubble(pending) } } }
        composeRule.onNodeWithContentDescription("Uploading \u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
    }

    /**
     * A pending large video is sent from its staged file, so its bubble never resolves a file for it, and a tap on
     * its play disc, whose touch target is at least 48 dp, opens nothing.
     */
    @Test fun stagedFileVideoBubbleNeverResolvesAFileAndATapOpensNothing() {
        val pending = queueFileBacked(stagedVideo())
        val entry = pendingVisual(pending)
        val resolved = AtomicInteger()
        val opened = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                VideoBubble(pending, entry, countingResolver(resolved), uploading = true) { opened.incrementAndGet() }
            }
        }
        composeRule
            .onNodeWithTag(videoAttachmentOpenTestTag(pending.record.messageIdHex, entry.index))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.waitForIdle()
        assertEquals(0, resolved.get())
        assertEquals(0, opened.get())
    }

    /** A pending small video held in memory still resolves its file from those bytes, so the count above is real. */
    @Test fun inMemoryPendingVideoBubbleResolvesItsFile() {
        val pending = queueFileBacked(smallVideo())
        val entry = pendingVisual(pending)
        val resolved = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme { VideoBubble(pending, entry, countingResolver(resolved), uploading = true) }
        }
        composeRule.waitUntil(timeoutMillis = 10_000) { resolved.get() > 0 }
    }

    /**
     * In a pending album, the tile of a large video sent from its staged file never resolves a file, never shows the
     * Download glyph, and a tap on it opens nothing.
     */
    @Test fun stagedFileAlbumTileNeverResolvesShowsNoDownloadAndATapOpensNothing() {
        val pending = queueFileBacked(stagedVideo(), smallVideo())
        val entry = pendingVisual(pending)
        val resolved = AtomicInteger()
        val taps = AtomicInteger()
        composeRule.setContent { WhiteNoiseTheme { AlbumTile(pending, entry, countingResolver(resolved), taps) } }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(pending.record.messageIdHex, entry.index)).performClick()
        composeRule.waitForIdle()
        assertEquals(0, resolved.get())
        assertEquals(0, taps.get())
        composeRule.onAllNodesWithContentDescription("Open").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Video").assertExists()
    }

    /** Shows [pending]'s uploading album grid, taps the tile at [tile] and returns the viewer requests it sent. */
    private fun openPendingAlbumTile(
        pending: TimelineMessage,
        tile: Int,
    ): List<ConversationMediaViewerOpenRequest> {
        val messageId = pending.record.messageIdHex
        val visuals = bubbleMedia(emptyList(), controller.pendingAttachmentsList(messageId)).pendingVisuals
        val opened = mutableListOf<ConversationMediaViewerOpenRequest>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaVisualGridBubble(
                    item = pending,
                    attachments = visuals,
                    controller = controller,
                    appState = appState,
                    onOpenConversationMedia = { opened += it },
                    mine = true,
                    uploading = true,
                )
            }
        }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(messageId, tile)).performClick()
        composeRule.waitForIdle()
        return opened
    }

    /** The "+N" tile of a pending album still opens it when its frame is a video sent from its staged file. */
    @Test fun overflowTileOverAStagedFileVideoOpensTheNextItem() {
        val leading = Array(4) { smallVideo() }
        val pending = queueFileBacked(*leading, stagedVideo(), smallVideo())
        val opened = openPendingAlbumTile(pending, tile = 4)
        assertEquals(5, opened.single().tappedAttachmentIndex)
        assertEquals(listOf(0, 1, 2, 3, 5), opened.single().attachments.map { it.index })
    }

    /**
     * A large audio file sent from its staged file shows the pending file card with the bytes its upload reports,
     * not an audio player that could only fail to load it.
     */
    @Test fun stagedFileAudioShowsTheFileCardWithItsBytes() {
        val pending = queueFileBacked(stagedFile("audio/mpeg", "song.mp3", dim = null))
        retainedUpload(pending).reportTransferProgress(halfUploaded)
        composeRule.setContent { WhiteNoiseTheme { Box(Modifier.fillMaxSize()) { Bubble(pending) } } }
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
    }

    /** The album tile of a pending small video held in memory still resolves its file, so the count above is real. */
    @Test fun inMemoryPendingAlbumTileResolvesItsFile() {
        val pending = queueFileBacked(stagedVideo(), smallVideo())
        val entry = pendingVisual(pending, position = 1)
        val resolved = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme { AlbumTile(pending, entry, countingResolver(resolved), AtomicInteger()) }
        }
        composeRule.waitUntil(timeoutMillis = 10_000) { resolved.get() > 0 }
    }

    /**
     * Opening another item of a pending album leaves out the large video still being sent from its staged file,
     * since the viewer could only fail to load it.
     */
    @Test fun albumViewerLeavesOutAVideoSentFromItsStagedFile() {
        val pending = queueFileBacked(stagedVideo(), smallVideo())
        val opened = openPendingAlbumTile(pending, tile = 1)
        assertEquals(listOf(1), opened.single().attachments.map { it.index })
    }

    /**
     * The reader's own single video, still held in memory for its upload, is already on the device: one tap on its
     * bubble opens the viewer rather than downloading it, even before its local file has been materialized.
     */
    @Test fun anOwnVideoBubbleHeldInMemoryOpensOnTheFirstTap() {
        val pending = queueFileBacked(smallVideo())
        val opened = mutableListOf<ConversationMediaViewerOpenRequest>()
        composeRule.setContent {
            WhiteNoiseTheme {
                // The local file never arrives, so only the bytes held in memory can make the clip openable.
                VideoBubble(pending, pendingVisual(pending), { _, _, _, _, _, _, _ -> awaitCancellation() }) {
                    opened += it
                }
            }
        }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(pending.record.messageIdHex, 0)).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(0), opened.single().attachments.map { it.index })
    }

    /**
     * In a pending album, the tile of the reader's own video held in memory opens the viewer on its first tap, even
     * before its local file has been materialized.
     */
    @Test fun anOwnAlbumVideoHeldInMemoryOpensOnTheFirstTap() {
        val pending = queueFileBacked(stagedVideo(), smallVideo())
        val entry = pendingVisual(pending, position = 1)
        val taps = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                // The local file never arrives, so only the bytes held in memory can make the clip openable.
                AlbumTile(pending, entry, { _, _, _, _, _, _, _ -> awaitCancellation() }, taps)
            }
        }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(pending.record.messageIdHex, entry.index)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, taps.get())
    }

    /** Byte progress describes one file, so two pending documents keep their spinning rings without bytes. */
    @Test fun twoPendingDocumentsShowNoBytes() {
        val documents =
            listOf(
                PendingAttachment(ByteArray(4), "application/pdf", "first.pdf"),
                PendingAttachment(ByteArray(4), "application/pdf", "second.pdf"),
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaPendingPlaceholder(
                    documents,
                    failed = false,
                    uploadProgress = { FileUploadProgress(FileUploadPhase.PREPARING, 4 * MB, FILE_BYTES, 0u) },
                )
            }
        }
        composeRule.onAllNodesWithText("Preparing").assertCountEquals(0)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(2)
    }

    private fun captureSteps(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, fontScale = fontScale, rtl = rtl) { StepGallery() }
        }
        composeRule.onNodeWithText("Preparing").assertExists()
        composeRule.onNodeWithContentDescription("Preparing \u20682.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithText("Encrypting").assertExists()
        composeRule.onNodeWithContentDescription("Encrypting \u20686.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithText("\u20684.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        // The card's control and the video's play disc both speak the same step and bytes.
        val spoken = "Uploading \u20684.0 MB\u2069 of \u20688.0 MB\u2069"
        composeRule.onAllNodesWithContentDescription(spoken).assertCountEquals(2)
        composeRule.onNodeWithText("Retrying").assertExists()
        composeRule.onNodeWithText("Mirroring").assertExists()
        composeRule.onNodeWithContentDescription("Mirroring \u20681.0 MB\u2069 of \u20688.0 MB\u2069").assertExists()
        composeRule.onNodeWithText("Finishing").assertExists()
        composeRule.onAllNodesWithContentDescription("Finishing").assertCountEquals(2)
        composeRule.onAllNodesWithText("Uploading…").assertCountEquals(0)
        composeRule.onNodeWithText("Upload failed").assertExists()
        val uploading = requireNotNull(halfUploaded.toUploadProgress().ringFraction)
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(uploading, 0f..1f)))
            .assertCountEquals(2)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(3)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/pending-upload-progress-$name.png")
    }

    /** One card per upload step, a failed card that had progress, and the video ring with and without bytes. */
    @Composable
    private fun StepGallery() {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(8.dp),
        ) {
            listOf(
                FileUploadProgress(FileUploadPhase.PREPARING, 2 * MB, FILE_BYTES, 0u),
                FileUploadProgress(FileUploadPhase.ENCRYPTING, 6 * MB, FILE_BYTES, 0u),
                halfUploaded.toUploadProgress(),
                FileUploadProgress(FileUploadPhase.RETRYING, 0L, 0L, 1u),
                FileUploadProgress(FileUploadPhase.MIRRORING, MB, FILE_BYTES, 1u),
                finishing,
            ).forEachIndexed { index, progress ->
                PendingFilePill(
                    fileName = "report-$index.pdf",
                    mediaType = "application/pdf",
                    sizeBytes = FILE_BYTES,
                    failed = false,
                    statusLabel = "Uploading…",
                    uploadProgress = progress,
                )
            }
            PendingFilePill(
                fileName = "failed.pdf",
                mediaType = "application/pdf",
                sizeBytes = FILE_BYTES,
                failed = true,
                statusLabel = "Upload failed",
                onRetry = {},
                uploadProgress = FileUploadProgress(FileUploadPhase.PREPARING, 4 * MB, FILE_BYTES, 0u),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                VideoDisc(halfUploaded.toUploadProgress())
                VideoDisc(finishing)
            }
        }
    }

    /** The video tile's play disc around [VideoUploadIndicator], as the pending video bubble draws it. */
    @Composable
    private fun VideoDisc(progress: FileUploadProgress) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.6f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = CircleShape,
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) { VideoUploadIndicator { progress } }
        }
    }

    private fun retainedUpload(pending: TimelineMessage) =
        requireNotNull(appState.retainedMediaUploads(appState.activeAccountRef, group().groupIdHex).get(pending.id))

    private fun stagedVideo(): PendingAttachment = stagedFile("video/mp4", "large.mp4", dim = "1280x720")

    /** One large [mediaType] file named [name] staged to a private file, as a pick above the in-memory budget is. */
    private fun stagedFile(
        mediaType: String,
        name: String,
        dim: String?,
    ): PendingAttachment {
        val content = ByteArray(FILE_BYTES.toInt())
        val read = readStagedDocument(temporary.root, FILE_BYTES) { ByteArrayInputStream(content) }
        val source = (read as StagedDocumentRead.Success).source
        stagedSources += source
        return PendingAttachment(ByteArray(0), mediaType, name, dim, sourceFile = source)
    }

    private fun smallVideo() = PendingAttachment(ByteArray(16) { 1 }, "video/mp4", "small.mp4", "1280x720")

    /** The pending visual of [message] at [position] among its bubble's visuals. */
    private fun pendingVisual(
        message: TimelineMessage,
        position: Int = 0,
    ): IndexedValue<MediaAttachmentReferenceFfi> {
        val pendingAttachments = controller.pendingAttachmentsList(message.record.messageIdHex)
        return bubbleMedia(emptyList(), pendingAttachments).pendingVisuals[position]
    }

    /** A video file resolver that counts its calls and then fails, as resolving a send that is not published does. */
    private fun countingResolver(calls: AtomicInteger): VideoViewerFileResolver =
        { _, _, _, _, _, _, _ ->
            calls.incrementAndGet()
            throw IOException("not published")
        }

    @Composable
    private fun VideoBubble(
        message: TimelineMessage,
        entry: IndexedValue<MediaAttachmentReferenceFfi>,
        videoFileResolver: VideoViewerFileResolver,
        uploading: Boolean = false,
        onOpen: (ConversationMediaViewerOpenRequest) -> Unit = {},
    ) = MediaVideoBubble(
        item = message,
        attachmentIndex = entry.index,
        reference = entry.value,
        controller = controller,
        appState = appState,
        onOpenConversationMedia = onOpen,
        mine = true,
        videoFileResolver = videoFileResolver,
        uploading = uploading,
    )

    /** Composes the album tile of [entry] in [message] with [videoFileResolver], counting taps in [taps]. */
    @Composable
    private fun AlbumTile(
        message: TimelineMessage,
        entry: IndexedValue<MediaAttachmentReferenceFfi>,
        videoFileResolver: VideoViewerFileResolver,
        taps: AtomicInteger,
    ) = MediaVideoGridTile(
        messageIdHex = message.record.messageIdHex,
        attachmentIndex = entry.index,
        reference = entry.value,
        controller = controller,
        appState = appState,
        mine = true,
        onTap = { taps.incrementAndGet() },
        overflowCount = 0,
        modifier = Modifier.size(160.dp),
        uploading = true,
        videoFileResolver = videoFileResolver,
    )

    /** Queues [attachments] as one optimistic pending send through the real controller. */
    private fun queueFileBacked(vararg attachments: PendingAttachment): TimelineMessage =
        runBlocking {
            controller.retryMembers()
            val queued = requireNotNull(controller.queueAttachments(attachments = attachments.toList(), caption = null))
            TimelineMessage(
                id = queued.key,
                record = queued.optimistic,
                status = MessageStatus.Pending,
                timelineOrder = queued.optimisticOrder,
            )
        }
}
