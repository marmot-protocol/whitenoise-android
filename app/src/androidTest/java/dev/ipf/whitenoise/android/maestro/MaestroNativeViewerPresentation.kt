package dev.ipf.whitenoise.android.maestro

import android.graphics.Bitmap
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewer
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.medialibrary.SharedLibraryViewer
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaTile
import dev.ipf.whitenoise.android.ui.medialibrary.SharedMediaViewerSelection
import java.io.ByteArrayOutputStream

/** Actual gallery/pager/decoder UI, with generated PNG bytes at its existing presentation boundary. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroNativeViewerPresentation(fixture: MaestroPresentationFixture) {
    val chat = checkNotNull(fixture.nativeChat)
    val message = checkNotNull(chat.latest)
    val count = if (fixture.scenario.endsWith("gallery")) 2 else 1
    val pages =
        remember(fixture) {
            (0 until count).map { index ->
                nativeViewerPage(fixture, message.messageIdHex, index)
            }
        }
    val bytes =
        remember(fixture) {
            ByteArrayOutputStream().use { output ->
                check(fixture.bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        }
    ConversationMediaViewer(
        controller = checkNotNull(fixture.nativeController),
        appState = fixture.appState,
        conversationVisualPages = pages,
        messageIdHex = message.messageIdHex,
        attachments = pages.map { IndexedValue(it.attachmentIndex, it.reference) },
        tappedAttachmentIndex = 0,
        sender = checkNotNull(fixture.appState.activeAccount).accountIdHex,
        recordedAt = 1_800_000_000u,
        mine = true,
        onDismiss = { fixture.finish("dismiss") },
        imageBytes = { page ->
            check(page in pages)
            fixture.imagePagesLoaded.add(page.attachmentIndex)
            if (fixture.scenario.endsWith("malformed")) byteArrayOf(1, 2, 3) else bytes
        },
    )
}

/** Opens the gallery viewer for one locally seeded image and observes Back clearing its selection. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroSharedLibraryViewerPresentation(fixture: MaestroPresentationFixture) {
    val controller = checkNotNull(fixture.nativeController)
    val messageId = checkNotNull(checkNotNull(fixture.nativeChat).latest).messageIdHex
    val tiles =
        remember(fixture) {
            val page = nativeViewerPage(fixture, messageId, index = 0)
            listOf(
                SharedMediaTile(
                    messageIdHex = messageId,
                    attachmentIndex = page.attachmentIndex,
                    reference = page.reference.copy(fileName = "Fixture shared gallery.png"),
                    mine = page.mine,
                    recordedAt = page.recordedAt,
                    sender = page.sender,
                    isVideo = false,
                ),
            )
        }
    val selection = remember(fixture) { SharedMediaViewerSelection() }
    var ready by remember(fixture) { mutableStateOf(false) }
    var opened by remember(fixture) { mutableStateOf(false) }
    LaunchedEffect(fixture) {
        val key = controller.mediaCacheKey(checkNotNull(controller.boundAccountRef), messageId, 0)
        check(fixture.appState.cacheMediaPlaintext(key, fixture.emojiBytes))
        ready = true
    }
    LaunchedEffect(opened, selection.source) {
        if (opened && selection.source == null) fixture.finish("dismiss")
    }
    if (ready && !opened) {
        Button(onClick = {
            selection.select(messageId, 0)
            opened = true
        }) {
            Text("Open fixture gallery attachment")
        }
    }
    SharedLibraryViewer(
        visualTiles = tiles,
        viewerSelection = selection,
        isLoading = false,
        rangeLoading = false,
        controller = controller,
        appState = fixture.appState,
        onJumpToMessage = { error("Back must not jump to a message") },
    )
}

private fun nativeViewerPage(
    fixture: MaestroPresentationFixture,
    messageIdHex: String,
    index: Int,
) = MediaViewerPage(
    messageIdHex = messageIdHex,
    attachmentIndex = index,
    reference =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "11".repeat(32),
            plaintextSha256 = "22".repeat(32),
            nonceHex = "33".repeat(12),
            fileName = "Fixture viewer $index.png",
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1u,
            dim = null,
            thumbhash = null,
        ),
    mine = true,
    sender = checkNotNull(fixture.appState.activeAccount).accountIdHex,
    recordedAt = 1_800_000_000u,
)
