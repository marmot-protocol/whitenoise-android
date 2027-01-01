package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationMessageFfi
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationPageDirectionFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.ConversationWindowSnapshotFfi
import dev.ipf.marmotkit.ConversationWindowSubscriptionInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.CopyOnWriteArrayList

/**
 * MDK's native conversation window over a stored chat of [rows], with its placement rules: every command answers with
 * one contiguous slice of at most 200 rows, a page grows it by the rows asked for, an anchor outside it is refused,
 * and a return to the latest starts again from the opening size.
 */
internal class BoundedConversationWindow(
    val rows: MutableList<TimelineMessageRecordFfi>,
) : ConversationWindowSubscriptionInterface {
    private val replacements = Channel<ConversationWindowSnapshotFfi>(Channel.UNLIMITED)
    private var limit = OPENING_ROWS
    private var slice = IntRange.EMPTY

    /** Index in [rows] of the anchor; null while the window follows the latest. */
    private var anchor: Int? = null
    private var sequence = 0uL

    /** The commands that ran, in order. */
    val commands = CopyOnWriteArrayList<String>()

    /** While set, a jump to a message that is still there waits for it and then times out. */
    @Volatile var jumpTimeout: CompletableDeferred<Unit>? = null

    @Volatile private var current = place(anchor = null, before = 0)

    override fun snapshot(): ConversationWindowSnapshotFfi = current

    override suspend fun next(): ConversationWindowSnapshotFfi? = replacements.receiveCatching().getOrNull()

    override suspend fun cancel() {
        replacements.close()
    }

    /** Stores a newer message, which moves a window that follows the latest. */
    fun receive(row: TimelineMessageRecordFfi) {
        rows += row
        if (anchor == null) replacements.trySend(place(anchor = null, before = 0).also { current = it })
    }

    /** Grows the window by [count] rows from its anchor, up to the 200 that MDK keeps. */
    override suspend fun page(
        revision: ConversationWindowRevisionFfi,
        direction: ConversationPageDirectionFfi,
        count: UInt,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi =
        command(revision, direction.name) {
            val from = anchor ?: slice.last
            val asked = limit + count.toInt()
            limit = asked.coerceAtMost(CONVERSATION_WINDOW_MAX_ROWS.toInt())
            when (direction) {
                ConversationPageDirectionFfi.OLDER ->
                    place(from, (from - slice.first + count.toInt()).coerceAtMost(limit - 1))
                ConversationPageDirectionFfi.NEWER ->
                    place(from, (from - slice.first - (asked - limit)).coerceAtLeast(0))
            }
        }

    /** Anchors the window at a row it holds. Any other row is refused, as by MDK. */
    override suspend fun setVisibleAnchor(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi =
        command(revision, "ANCHOR") {
            val index = rows.indexOfFirst { it.messageIdHex == messageIdHex }
            if (index !in slice) throw MarmotKitException.ConversationWindowAnchorOutside()
            place(index, index - slice.first)
        }

    /** Puts the message in the middle of a window that keeps its size. */
    override suspend fun jumpToMessage(
        revision: ConversationWindowRevisionFfi,
        messageIdHex: String,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi =
        command(revision, "JUMP") {
            val index = rows.indexOfFirst { it.messageIdHex == messageIdHex }
            if (index < 0) throw MarmotKitException.ConversationWindowMessageNotRetained()
            jumpTimeout?.let { timeout ->
                timeout.await()
                throw MarmotKitException.ConversationWindowTimedOut()
            }
            place(index, (limit - 1) / 2)
        }

    /** Starts again from the opening size, which MDK does since 0.25.0-rc.4. */
    override suspend fun returnToLatest(
        revision: ConversationWindowRevisionFfi,
        timeoutMs: UInt,
    ): ConversationWindowSnapshotFfi =
        command(revision, "LATEST") {
            limit = OPENING_ROWS
            place(anchor = null, before = 0)
        }

    /** Runs one command on the current window. A caller that still has an older one is refused. */
    private inline fun command(
        revision: ConversationWindowRevisionFfi,
        name: String,
        move: () -> ConversationWindowSnapshotFfi,
    ): ConversationWindowSnapshotFfi {
        if (revision != current.revision) throw MarmotKitException.ConversationWindowStale()
        commands += name
        return move().also { current = it }
    }

    /** The window of [limit] rows with [before] of them ahead of [anchor], or the newest ones without an anchor. */
    private fun place(
        anchor: Int?,
        before: Int,
    ): ConversationWindowSnapshotFfi {
        val start = (if (anchor == null) rows.size - limit else anchor - before).coerceAtLeast(0)
        val end = (start + limit - 1).coerceAtMost(rows.lastIndex)
        this.anchor = anchor
        slice = (end - limit + 1).coerceAtLeast(0)..end
        sequence += 1uL
        val kind = if (anchor == null) ConversationAnchorKindFfi.LATEST else ConversationAnchorKindFfi.RETAINED
        val frame = MarmotWindowTestFakes.conversationFrame("Window")
        return ConversationWindowSnapshotFfi(
            revision = ConversationWindowRevisionFfi("bounded", sequence),
            header = frame.header,
            messages = rows.slice(slice).map { ConversationMessageFfi(it, noReferences(it)) },
            identities = emptyList(),
            readState = frame.readState,
            draft = frame.draft,
            pendingConfirmation = false,
            anchor = ConversationAnchorOutcomeFfi(kind, ((anchor ?: end) - slice.first).toUInt()),
            hasMoreBefore = slice.first > 0,
            hasMoreAfter = end < rows.lastIndex,
        )
    }

    /** The references of a message without a reply, mentions or reactions. */
    private fun noReferences(row: TimelineMessageRecordFfi) =
        ConversationMessageReferencesFfi(
            messageIdHex = row.messageIdHex,
            sender = row.sender,
            replyAuthor = null,
            mentions = emptyList(),
            mentionsTruncated = false,
            mentionsViewer = false,
            replyMentions = emptyList(),
            replyMentionsTruncated = false,
            system = null,
            reactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL),
        )

    private companion object {
        const val OPENING_ROWS = 50
    }
}
