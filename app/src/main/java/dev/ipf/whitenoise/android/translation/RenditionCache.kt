package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.mutableStateMapOf

/** How many translated parts a conversation keeps, so also the most that one message can show. */
internal const val MAX_RENDITIONS = 64

/** The finished translations of one conversation and their age. [ConversationTranslationSession] states the rules. */
internal class RenditionCache {
    val renditions = mutableStateMapOf<TranslationSource, TranslationRendition>()
    private val byAge = LinkedHashSet<TranslationSource>()

    /**
     * Keeps [rendition] as the newest result. A full cache reports the result that makes room for it to [givenUp], or
     * drops the new one when none may leave.
     */
    fun add(
        source: TranslationSource,
        rendition: TranslationRendition,
        asked: Boolean,
        givenUp: (TranslationSource, TranslationRendition) -> Unit,
    ) {
        if (renditions.size >= MAX_RENDITIONS) {
            val leaving = replaceableBy(source, asked) ?: return
            renditions[leaving]?.let { givenUp(leaving, it) }
            remove(leaving)
        }
        renditions[source] = rendition
        byAge.add(source)
    }

    /**
     * The result that makes room for [source]: the oldest one off screen, of its own message only when no other has
     * one. A result that the reader [asked] for can also replace the oldest one on screen, but not of its own message.
     */
    private fun replaceableBy(
        source: TranslationSource,
        asked: Boolean,
    ): TranslationSource? {
        val (own, others) = byAge.partition { it.messageId == source.messageId }
        return others.firstOrNull(::isOffScreen)
            ?: own.firstOrNull(::isOffScreen)
            ?: others.firstOrNull().takeIf { asked }
    }

    /** Whether the part behind [source] is hidden or its bubble left the screen. */
    private fun isOffScreen(source: TranslationSource): Boolean = renditions[source]?.rowComposed == false

    /** Makes the result for [source] the newest, so it is the last of its kind to make room. */
    fun renew(source: TranslationSource) {
        if (byAge.remove(source)) byAge.add(source)
    }

    /** Forgets the result for [source]. */
    fun remove(source: TranslationSource) {
        renditions.remove(source)
        byAge.remove(source)
    }

    /** Forgets every result. */
    fun clear() {
        renditions.clear()
        byAge.clear()
    }
}
