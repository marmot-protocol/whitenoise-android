@file:OptIn(ExperimentalFoundationApi::class)

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.net.Uri
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/**
 * Images offered to the composer by a paste, a drop or the keyboard. Whoever takes the offer reads [uris] off the main
 * thread and calls [release] once, when it needs no further access to them. [declaredMime] is the exact image type the
 * sender named, for a provider that does not know the type of its own file.
 */
internal class ComposerImageOffer(
    val uris: List<Uri>,
    val declaredMime: String? = null,
    val release: () -> Unit = {},
)

/**
 * The composer's one entry for images from other apps. Both callbacks run on the main thread and must answer now, so
 * they claim the URIs of a clip that declares an image without asking the provider anything (#3715). The conversation
 * then resolves each type and copies the bytes off the main thread, skipping a URI that is not an image.
 */
@Stable
internal class ComposerImageReceiver(
    private val canReceive: () -> Boolean,
    private val takeOffer: () -> ((ComposerImageOffer) -> Unit)?,
) : ReceiveContentListener {
    /** Claims the URIs of a pasted or dropped image clip and returns everything else to the text field. */
    override fun onReceive(transferableContent: TransferableContent): TransferableContent? {
        val take = takeOffer().takeIf { canReceive() } ?: return transferableContent
        if (!transferableContent.hasMediaType(MediaType.Image)) return transferableContent
        val imageUris = mutableListOf<Uri>()
        val remaining =
            transferableContent.consume { item ->
                item.uri?.also { imageUris += it } != null
            }
        if (imageUris.isNotEmpty()) take(ComposerImageOffer(imageUris.distinct()))
        return remaining
    }

    /**
     * Claims an image, GIF or sticker chosen on the keyboard (#6437). The keyboard's temporary read access is requested
     * here and handed back by the offer's release. Returns false, which tells the keyboard that nothing was inserted,
     * when the composer cannot take attachments, the content is not an image or its access was already withdrawn.
     */
    fun onKeyboardContent(
        content: InputContentInfo,
        flags: Int,
    ): Boolean {
        val take = takeOffer().takeIf { canReceive() && content.description.hasMimeType(IMAGE_MIME_TYPES) }
        val grants = flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0
        val accepted = take != null && (!grants || runCatching { content.requestPermission() }.isSuccess)
        if (accepted) {
            take(
                ComposerImageOffer(listOf(content.contentUri), content.exactImageType()) {
                    // The keyboard may be gone by now, and then there is no access left to hand back.
                    if (grants) runCatching { content.releasePermission() }
                },
            )
        }
        return accepted
    }

    /** The first image type that is not a wildcard, or null when the keyboard names none. */
    private fun InputContentInfo.exactImageType(): String? =
        (0 until description.mimeTypeCount)
            .map(description::getMimeType)
            .firstOrNull { it.startsWith("image/", ignoreCase = true) && !it.endsWith("*") }

    companion object {
        private const val IMAGE_MIME_TYPES = "image/*"

        /** What the editor tells keyboards it accepts. Some compare the exact type, so common ones are listed too. */
        val KEYBOARD_MIME_TYPES = arrayOf("image/gif", "image/webp", "image/png", "image/jpeg", IMAGE_MIME_TYPES)
    }
}

/** Keeps one receiver for the field, always answering with the latest [canReceive] and [onImages]. */
@Composable
internal fun rememberComposerImageReceiver(
    canReceive: () -> Boolean,
    onImages: ((ComposerImageOffer) -> Unit)?,
): ComposerImageReceiver {
    val latestCanReceive = rememberUpdatedState(canReceive)
    val latestOnImages = rememberUpdatedState(onImages)
    return remember { ComposerImageReceiver({ latestCanReceive.value() }, { latestOnImages.value }) }
}
