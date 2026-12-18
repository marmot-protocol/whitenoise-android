package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot

/**
 * Where each recently open conversation was scrolled, so returning to one restores its position. Keeps only the
 * [capacity] most recently saved conversations: saving past the limit drops the one saved longest ago, so the map
 * cannot grow with every chat opened in a long session. Reads observe Compose state; writes are main-thread.
 */
internal class ConversationScrollSnapshots(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val entries = mutableStateMapOf<String, ConversationScrollSnapshot>()
    private val saveOrder = ArrayDeque<String>()

    val size: Int get() = entries.size

    operator fun get(key: String): ConversationScrollSnapshot? = entries[key]

    operator fun set(
        key: String,
        snapshot: ConversationScrollSnapshot,
    ) {
        saveOrder.remove(key)
        saveOrder.addLast(key)
        entries[key] = snapshot
        while (saveOrder.size > capacity) entries.remove(saveOrder.removeFirst())
    }

    fun remove(key: String) {
        saveOrder.remove(key)
        entries.remove(key)
    }

    fun isEmpty(): Boolean = entries.isEmpty()

    fun clear() {
        saveOrder.clear()
        entries.clear()
    }

    companion object {
        /** Comfortably above the retained conversation window, so a recently left chat still restores its scroll. */
        const val DEFAULT_CAPACITY = 32
    }
}
