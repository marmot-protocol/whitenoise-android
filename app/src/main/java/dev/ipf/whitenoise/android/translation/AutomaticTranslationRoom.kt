package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** How many translated parts a conversation keeps, so also the most that one message can show. */
internal const val MAX_RENDITIONS = 64

/**
 * Hands out the places of the bounded translation cache to automatic work on screen. A message gets a place for each
 * of its parts before the first one is requested, or waits. Without that, a finished part would push out another
 * visible one, which would be asked for again, without end.
 */
internal class AutomaticTranslationRoom {
    /** Changes when waiting work may ask again: a request ended, or a place that a message waits for became free. */
    var revision by mutableStateOf(0L)
        private set

    // Unfinished automatic work on screen whose result was promised a place.
    private val promised = mutableSetOf<TranslationSource>()
    private var messageWaits = false

    /**
     * Promises the parts [wanted] by one message a place beside the results on screen, counted by [onScreen], and the
     * work that is [pending] or promised already. When they do not all fit, none is promised and the message waits.
     */
    fun admit(
        wanted: Set<TranslationSource>,
        onScreen: Int,
        pending: Set<TranslationSource>,
    ): Boolean {
        val fits = onScreen + (promised + pending + wanted).size <= MAX_RENDITIONS
        if (fits) {
            promised += wanted
        } else {
            messageWaits = true
            // Rows that scrolled back in can take the room of parts that still queue, which then wait again.
            if (promised.removeAll(wanted)) placeFreed()
        }
        return fits
    }

    /** The request for [source] finished, failed or was cancelled, which frees its turn and its unused place. */
    fun requestEnded(source: TranslationSource) {
        promised.remove(source)
        messageWaits = false
        revision += 1L
    }

    /** [source] left the screen or is gone, so its place is free for a message that waits. */
    fun left(source: TranslationSource) {
        promised.remove(source)
        placeFreed()
    }

    /** Forgets all claims; the caller's reset wakes the rows on screen. */
    fun clear() {
        promised.clear()
        messageWaits = false
    }

    /** Wakes the rows on screen only when one of them waits for a place. */
    private fun placeFreed() {
        if (!messageWaits) return
        messageWaits = false
        revision += 1L
    }
}
