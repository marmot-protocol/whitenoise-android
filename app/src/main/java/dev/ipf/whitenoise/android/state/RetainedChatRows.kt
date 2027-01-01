package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.withholdsPictures

/**
 * The rows a chat list retains, in list order, which also say whether each chat withholds its pictures (#6279). A
 * waiting download reads picture evidence from any thread, including while a hidden list publishes nothing. The full
 * rows belong to the main thread.
 *
 * A chat that withholds its pictures keeps that answer when its row goes, because the row can leave the loaded window,
 * or be deleted with the chat, before the downloads get their turn. A new row replaces the answer, and so does a new
 * group record of a chat without a row.
 */
internal class RetainedChatRows private constructor(
    private val rows: LinkedHashMap<String, ChatListRowFfi>,
    private val hasSelection: (String) -> Boolean,
    private val presentedPeer: (String) -> String?,
) : MutableMap<String, ChatListRowFfi> by rows {
    private var withheld by mutableStateOf<Map<String, Boolean>>(emptyMap())
    private val pictureRows = mutableStateMapOf<String, RetainedPictureRow>()
    private var replacing = false

    /** [withheld] for a change to it, which must not make the caller's composition depend on it. */
    private val current: Map<String, Boolean> get() = Snapshot.withoutReadObservation { withheld }

    /** Starts without a row. [presentedPeer] reads the controller's current native presentation by row key. */
    constructor(
        hasSelection: (String) -> Boolean = { false },
        presentedPeer: (String) -> String? = { null },
    ) : this(LinkedHashMap(), hasSelection, presentedPeer)

    /** Whether the chat of [key] withholds its pictures, or null when no row has said so. */
    fun withholdsPictures(key: String): Boolean? = withheld[key]

    /** The current identity evidence for [key], readable by a queued picture download. */
    fun pictureRow(key: String): RetainedPictureRow? = pictureRows[key]

    /** Withholds the pictures of the chat of [key], which was deleted on this device. */
    fun withholdDeleted(key: String) {
        withheld = current + (key to true)
    }

    /** Leaves the chats of [keys] to the group records that MDK has just sent, as far as no row speaks for them. */
    fun yieldToRecords(keys: Collection<String>) {
        val outdated = current.keys.filter { it !in rows && it in keys }
        if (outdated.isNotEmpty()) withheld = current - outdated.toSet()
    }

    /** Retains [value]. Most updates do not change what the row says about its pictures, and those publish nothing. */
    override fun put(
        key: String,
        value: ChatListRowFfi,
    ): ChatListRowFfi? {
        val previous = rows.put(key, value)
        if (!replacing) {
            pictureRows[key] = value.pictureRow(key, presentedPeer, hasSelection(key))
            if (current[key] != value.withholdsPictures) withheld = current + (key to value.withholdsPictures)
        }
        return previous
    }

    /** Retains every row of [from]. */
    override fun putAll(from: Map<out String, ChatListRowFfi>) {
        rows.putAll(from)
        publish()
    }

    /** Drops one row. */
    override fun remove(key: String): ChatListRowFfi? = rows.remove(key).also { publish() }

    /** Drops every row with everything it said, as for another account. */
    override fun clear() {
        rows.clear()
        pictureRows.clear()
        withheld = emptyMap()
    }

    /** Drops every row and retains those that [fill] puts, and answers for all of them at once. */
    fun replace(fill: () -> Unit) {
        replacing = true
        try {
            rows.clear()
            fill()
        } finally {
            replacing = false
            publish()
        }
    }

    /** Answers for every retained row, and for the chats without one that withheld their pictures. */
    private fun publish() {
        val currentRows = rows.mapValues { (key, row) -> row.pictureRow(key, presentedPeer, hasSelection(key)) }
        Snapshot.withMutableSnapshot {
            pictureRows.clear()
            pictureRows.putAll(currentRows)
        }
        withheld = current.filterValues { it } + rows.mapValues { (_, row) -> row.withholdsPictures }
    }
}

/** The native fields a live row contributes to an open recipient picker's picture permission. */
internal data class RetainedPictureRow(
    val groupIdHex: String,
    val archived: Boolean,
    val withholdsPictures: Boolean,
    val lastSender: String?,
    val directPeer: String?,
    val hasSelectedAvatar: Boolean,
)

private fun ChatListRowFfi.pictureRow(
    key: String,
    presentedPeer: (String) -> String?,
    hasSelection: Boolean,
): RetainedPictureRow =
    RetainedPictureRow(
        groupIdHex = groupIdHex,
        archived = archived,
        withholdsPictures = withholdsPictures,
        lastSender = lastMessage?.sender,
        hasSelectedAvatar = hasSelection,
        directPeer = if (conversationKind == ChatConversationKindFfi.DIRECT) presentedPeer(key) else null,
    )
