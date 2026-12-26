package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentResolver
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.ui.conversation.media.DEFAULT_PROVIDER_READ_TIMEOUT_MS
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadResult
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Knows whether the composer is preparing its shelf and which of the picks are photos, the only kind Send may take
 * before it is prepared (#5944). Main-thread confined.
 */
@Stable
internal class EarlyPhotoReadiness {
    private var types by mutableStateOf<Map<String, String>>(emptyMap())
    private var passes by mutableIntStateOf(0)

    /** Whether a pass over the shelf is running, including one still waiting for its turn. */
    val passRunning: Boolean
        get() = passes > 0

    /** Whether the provider said the pick in [slotId] is a photo; false until it answered. */
    fun isPhoto(slotId: String): Boolean = photoType(slotId) != null

    /** The photo type the provider declared for the pick in [slotId], or null while it is not known to be a photo. */
    fun photoType(slotId: String): String? = types[slotId]?.takeIf { it.startsWith("image/", ignoreCase = true) }

    /** Counts [pass] as running from its start to its end, however it ends. */
    suspend fun duringPass(pass: suspend () -> Unit) {
        passes += 1
        try {
            pass()
        } finally {
            passes -= 1
        }
    }

    /**
     * Asks the providers, each on a stall-watched worker, which of [slots] are photos. Answers are kept for the
     * screen's life. A provider that does not answer within [providerReadTimeoutMs] is asked again on the next pass,
     * and until then its pick is not a photo, so it never lets Send take a pick nobody could read (#5847).
     */
    suspend fun classify(
        contentResolver: ContentResolver,
        slots: List<PendingMediaSlot>,
        providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS,
    ) {
        val unknown = slots.filter { it.id !in types }
        if (unknown.isEmpty()) return
        val answers =
            coroutineScope {
                unknown
                    .map { slot ->
                        async {
                            val read =
                                runBoundedProviderRead(providerReadTimeoutMs, authority = slot.uri.authority) {
                                    safeGetType(contentResolver, slot.uri)
                                }
                            (read as? ProviderReadResult.Completed)?.let { slot.id to it.value }
                        }
                    }.awaitAll()
                    .filterNotNull()
            }
        types += answers
    }
}

/** Whether the composer is still working through its shelf, so some picks may yet become ready. */
private val ConversationMediaDraftState.isWorking: Boolean
    get() = isPreparing || early.passRunning

/** Whether the native draft already holds the prepared body of the pick in [slotId]. */
private fun ConversationMediaDraftState.holds(slotId: String) = slotId in backedPhotos || slotId in preparedPhotos

/**
 * Whether Send has to wait for the picks in [slots] and [documents]. Photos never hold it up: the send prepares them
 * itself. A video or document must finish first, and so must every pick of a reply, whose attachments share one
 * native draft. Once the composer has stopped working, a pick it could not prepare no longer blocks.
 */
internal fun ConversationMediaDraftState.blocksSend(
    slots: List<PendingMediaSlot>,
    documents: List<Uri>,
    isReply: Boolean,
): Boolean =
    when {
        !isWorking -> false
        isReply -> isPreparing
        else -> slots.any { !holds(it.id) && !early.isPhoto(it.id) } || documents.any { it !in preparedDocuments }
    }

/** The declared type of each photo in [slots] a non-reply Send takes over before the composer prepared it, by id. */
internal fun ConversationMediaDraftState.unpreparedPhotos(slots: List<PendingMediaSlot>): Map<String, String> =
    if (isWorking) {
        slots.filterNot { holds(it.id) }.mapNotNull { slot -> early.photoType(slot.id)?.let { slot.id to it } }.toMap()
    } else {
        emptyMap()
    }
