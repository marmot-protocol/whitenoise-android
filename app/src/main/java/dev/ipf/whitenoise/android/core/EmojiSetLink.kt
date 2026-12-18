package dev.ipf.whitenoise.android.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

private const val EMOJI_SET_KIND = 30030u
private const val MAX_SET_LINK_LENGTH = 2048
private const val NADDR_PREFIX = "naddr1"

/** Cheap precheck avoiding background hops for ordinary text that cannot carry an `naddr1` emoji-set pointer. */
internal fun mayBeEmojiSetAddress(input: String): Boolean {
    val text = input.trim()
    return text.length <= MAX_SET_LINK_LENGTH && text.contains(NADDR_PREFIX, ignoreCase = true)
}

/** Extracts an emoji-set address from paste or share without ever opening the HTTP URL. */
internal fun emojiSetAddress(input: String): String? =
    extractEmojiSetCandidate(input)?.let { reference ->
        val address = NostrEventReferenceDecoder.eventReference(reference) as? NostrEventReference.Address
        reference.takeIf { address?.kind == EMOJI_SET_KIND }
    }

/** Cache-only [emojiSetAddress] for Compose initial state; never invokes UniFFI. */
internal fun cachedEmojiSetAddress(input: String): String? =
    extractEmojiSetCandidate(input)?.let { reference ->
        val address = NostrEventReferenceDecoder.cachedEventReference(reference) as? NostrEventReference.Address
        reference.takeIf { address?.kind == EMOJI_SET_KIND }
    }

/** Off-main [emojiSetAddress] for interactive search and share sheets. */
internal suspend fun resolveEmojiSetAddress(input: String): String? =
    extractEmojiSetCandidate(input)?.let { reference ->
        val resolved =
            NostrEventReferenceDecoder.cachedEventReference(reference)
                ?: withContext(Dispatchers.Default) { NostrEventReferenceDecoder.eventReference(reference) }
        reference.takeIf { (resolved as? NostrEventReference.Address)?.kind == EMOJI_SET_KIND }
    }

/** Resolves a `30030:` coordinate or pasted `naddr1` emoji-set search query off the main thread. */
internal suspend fun resolveEmojiSetSearchAddress(query: String): String? =
    query.takeIf { it.startsWith("30030:") }
        ?: query.takeIf(::mayBeEmojiSetAddress)?.let { resolveEmojiSetAddress(it) }

/**
 * Serializes emoji-set search address resolution so a slow off-main `naddr1` decode superseded by
 * a newer search never navigates to or opens the stale set.
 */
internal class EmojiSetSearchCoordinator(
    private val scope: CoroutineScope,
    private val resolveAddress: suspend (String) -> String? = ::resolveEmojiSetSearchAddress,
) {
    private var generation = 0L
    private var pendingResolveJob: Job? = null

    /** Cancels any pending address decode and routes [query] if it is still the latest submission. */
    fun submit(
        query: String,
        onDiscover: suspend (String) -> Unit,
        onPreview: ((String) -> Unit)?,
        onOpen: suspend (String) -> Unit,
    ) {
        val token = ++generation
        pendingResolveJob?.cancel()
        pendingResolveJob = null
        val job =
            scope.launch {
                val address = resolveAddress(query)
                if (token != generation) return@launch
                pendingResolveJob = null
                when {
                    address == null -> onDiscover(query)
                    onPreview != null -> onPreview(address)
                    else -> onOpen(address)
                }
            }
        pendingResolveJob = job.takeIf { it.isActive }
    }
}

/** Unwraps an optional `nostr:` or `https://` wrapper and returns a bounded `naddr1` candidate, or null. */
private fun extractEmojiSetCandidate(input: String): String? {
    val text = input.trim()
    val candidate =
        when {
            text.length > MAX_SET_LINK_LENGTH -> null
            text.startsWith("nostr:", ignoreCase = true) -> text.substringAfter(':')
            text.startsWith("https://", ignoreCase = true) ->
                runCatching { URI(text).path?.substringAfterLast('/') }.getOrNull()
            else -> text
        }
    return candidate?.takeIf { it.startsWith(NADDR_PREFIX, ignoreCase = true) }
}
