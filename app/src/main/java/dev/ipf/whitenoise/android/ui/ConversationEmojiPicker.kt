package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationEmojiSource
import dev.ipf.whitenoise.android.state.EmojiSourceDefinitions
import dev.ipf.whitenoise.android.state.ReceivedCodeTexts
import dev.ipf.whitenoise.android.state.conversationEmojiSources
import dev.ipf.whitenoise.android.state.emojiSourceRows
import dev.ipf.whitenoise.android.state.readConversationEmojiArtwork
import dev.ipf.whitenoise.android.ui.conversation.messages.emojiArt
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Original sources for the current loaded conversation window, with artwork decoded only for visible cells. */
internal class ConversationEmojiPicker(
    val sources: Map<String, ConversationEmojiSource>,
    private val read: suspend (String, ConversationEmojiSource) -> EmojiArt?,
) {
    private val decodes = Semaphore(2)

    /** Uses the normal policy-aware attachment reader and verifies plaintext before drawing received artwork. */
    suspend fun artwork(shortcode: String): EmojiArt? =
        decodes.withPermit {
            sources[shortcode]?.let { source ->
                read(shortcode, source)
            }
        }
}

/**
 * Drops received picker metadata and pixels whenever its account or controller changes, and re-derives sources only
 * when a loaded row that could define emoji changes, reusing tag reads for rows that did not.
 */
@Composable
internal fun rememberConversationEmojiPicker(controller: ConversationController): ConversationEmojiPicker? {
    val appState = controller.appState
    val owner = Triple(appState.activeAccountRef, appState.runtimeGeneration, appState.mediaUploadSessionEpoch())
    if (controller.boundAccountRef != owner.first) return null
    return key(controller, owner) {
        val picker by produceState<ConversationEmojiPicker?>(null) {
            val definitions: EmojiSourceDefinitions = HashMap()
            val texts = ReceivedCodeTexts()
            snapshotFlow { controller.emojiSourceRows(texts) }
                .collectLatest { rows ->
                    val sources = controller.conversationEmojiSources(rows, definitions)
                    if (sources != value?.sources.orEmpty()) {
                        value = conversationEmojiPicker(controller, sources)
                    }
                }
        }
        picker
    }
}

/** Creates visible-cell readers only when the current window contains received definitions. */
private fun conversationEmojiPicker(
    controller: ConversationController,
    sources: Map<String, ConversationEmojiSource>,
): ConversationEmojiPicker? {
    if (sources.isEmpty()) return null
    return ConversationEmojiPicker(sources) { code, source ->
        emojiArt(controller.mediaTrustDomain) {
            controller
                .readConversationEmojiArtwork(
                    code,
                    source,
                    AttachmentDownloadPriority.Automatic,
                    CustomEmojiStore.MAX_BYTES.toLong(),
                ).bytes
        }
    }
}
