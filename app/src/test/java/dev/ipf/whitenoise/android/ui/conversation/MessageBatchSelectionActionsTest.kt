package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageBatchSelectionActionsTest {
    @Test
    fun forwardDisabledWhenAnySelectedMessageIsNotForwardable() {
        val items =
            listOf(
                item("m1", forwardable = "one"),
                item("m2", forwardable = null),
            )

        val availability = batchSelectionActionAvailability(items, composerGate = ComposerGate.COMPOSER)

        assertFalse(availability.canForward)
        assertTrue(availability.canDelete)
    }

    @Test
    fun copyDisabledWhenAnySelectedMessageHasNoCopyableText() {
        val items =
            listOf(
                item("m1"),
                item("m2", copyable = null),
            )

        val availability = batchSelectionActionAvailability(items, composerGate = ComposerGate.COMPOSER)

        assertFalse(availability.canCopy)
    }

    /** Multi-select takes only kind-9 chats; single-message Copy owns poll copying. */
    @Test
    fun pollsAreExcludedFromMultiSelectCopy() {
        val noTokens = MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0))
        val poll =
            ConversationCoreRecords.received("poll", "[\"poll\",\"Lunch?\"]", kind = 1068uL, contentTokens = noTokens)

        val selectable =
            isBatchSelectableMessage(
                messageId = poll.messageIdHex,
                userVisibleMessage = MessageProjector.isChatKind(poll.kind),
                committedMessage = true,
                projectedDeleted = false,
                deletedMessageIds = emptySet(),
            )

        assertFalse(selectable)
        assertNull(MessageProjector.copyableText(poll))
    }

    @Test
    fun saveDisabledWhenAnySelectedMessageHasNoMedia() {
        val items =
            listOf(
                item("m1", saveable = true),
                item("m2", saveable = false),
            )

        val availability = batchSelectionActionAvailability(items, composerGate = ComposerGate.COMPOSER)

        assertFalse(availability.canSave)
    }

    @Test
    fun replyAndInfoOnlyForSingleSelection() {
        val single = batchSelectionActionAvailability(listOf(item("m1")), composerGate = ComposerGate.COMPOSER)
        assertTrue(single.canReply)
        assertTrue(single.canInfo)

        val multi =
            batchSelectionActionAvailability(
                listOf(item("m1"), item("m2")),
                composerGate = ComposerGate.COMPOSER,
            )
        assertFalse(multi.canReply)
        assertFalse(multi.canInfo)
    }

    /** Retained history allows batch Forward while only an active chat can receive Reply. */
    @Test
    fun batchReplyAndForwardFollowTheSourceChatGate() {
        val items = listOf(item("m1"))
        assertTrue(batchSelectionActionAvailability(items, composerGate = ComposerGate.COMPOSER).canReply)

        ComposerGate.entries
            .filter { it != ComposerGate.COMPOSER }
            .forEach { gate ->
                val availability = batchSelectionActionAvailability(items, composerGate = gate)
                assertFalse("reply must be disabled for $gate", availability.canReply)
                assertTrue(availability.canInfo)
                assertEquals(
                    "forward availability for $gate",
                    gate != ComposerGate.BLOCKED && gate != ComposerGate.INVITE,
                    availability.canForward,
                )
            }
    }

    @Test
    fun actionRowsWrapAndKeepDeleteOnItsOwnRowWhenNeeded() {
        val offered =
            listOf(
                MessageSelectionBarAction.Copy,
                MessageSelectionBarAction.Forward,
                MessageSelectionBarAction.Reply,
                MessageSelectionBarAction.Info,
                MessageSelectionBarAction.Save,
            )

        val rows = messageSelectionBarActionRows(offered = offered, maxActionsPerRow = 4)

        assertEquals(2, rows.size)
        assertEquals(offered.take(4), rows[0].actions)
        assertFalse(rows[0].includesDelete)
        assertEquals(listOf(MessageSelectionBarAction.Save), rows[1].actions)
        assertTrue(rows[1].includesDelete)
    }

    @Test
    fun actionRowsKeepDeleteOnSameRowWhenThereIsRoom() {
        val offered =
            listOf(
                MessageSelectionBarAction.Copy,
                MessageSelectionBarAction.Forward,
            )

        val rows = messageSelectionBarActionRows(offered = offered, maxActionsPerRow = 3)

        assertEquals(1, rows.size)
        assertEquals(offered, rows[0].actions)
        assertTrue(rows[0].includesDelete)
    }

    /** A frozen blocked conversation must not forward a selection captured before it changed. */
    @Test
    fun frozenBlockedSourceCannotForwardRetainedSelection() {
        val items = listOf(item("m1"))
        assertTrue(batchSelectionActionAvailability(items, ComposerGate.FROZEN).canForward)
        val blocked = batchSelectionActionAvailability(items, ComposerGate.FROZEN, restrictLocalActions = true)
        assertFalse(blocked.canForward)
    }

    /** Supplies a forwardable committed text message unless the case asks for less. */
    private fun item(
        id: String,
        copyable: String? = id,
        forwardable: String? = id,
        saveable: Boolean = false,
    ): BatchMessageActionItem =
        BatchMessageActionItem(
            messageId = id,
            senderId = "alice",
            senderDisplayName = "Alice",
            copyableText = copyable,
            forwardableText = forwardable,
            forwardPayload = forwardable?.let { ForwardMessagePayload.Text("source-group", id, it) },
            canDeleteForEveryone = false,
            hasSaveableMedia = saveable,
        )
}
