package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A removed target stops directing the next typed message, without erasing what the person typed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TypedComposerRemovedTargetTest {
    private val target = hexId(1)
    private val other = hexId(2)
    private val row = hydratedRecord(target, 1uL, "old")
    private val second = hydratedRecord(other, 2uL, "other")
    private val typed = TextFieldValue("unsent reply", TextRange(3))

    /** A live deletion clears only the matching reply. Reinstalling the same row never reselects it. */
    @Test
    fun liveRemovalEndsOnlyTheMatchingReply() =
        runBlocking {
            withSeededController(listOf(row, second)) { chat ->
                val field = ComposerTextState(typed, unsavedEdits = chat.unsavedEdits)
                chat.replyingTo = timelineAppMessage(target)
                chat.removeLive(other)
                assertEquals(target, chat.replyingTo?.messageIdHex)
                chat.removeLive(target)
                assertNull(chat.replyingTo)
                chat.applyTimelinePage(TimelinePageFfi(listOf(row), false, false), true, updatePagination = true)
                assertNull(chat.replyingTo)
                assertEquals(typed, field.currentValue)
            }
        }

    /** Deleted rows can stay on screen as tombstones instead of leaving via a Remove event. */
    @Test
    fun liveTombstoneKeepsTheTypedEditThroughTheComposersExitEffect() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                val field = chat.edit()
                val deletion =
                    TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, row.copy(deleted = true))
                chat.applyTimelineChanges(listOf(deletion))
                assertNull(chat.editingMessageId)
                field.finishEdit()
                assertEquals(typed, field.currentValue)
            }
        }

    /** Paging away is insufficient. Only a full refresh without the target proves the edit and reply are gone. */
    @Test
    fun wholeHistoryEndsOffscreenTargetsAndPreservesTheEdit() =
        runBlocking {
            withSeededController(listOf(row, second)) { chat ->
                val field = chat.edit()
                chat.replyingTo = timelineAppMessage(other)
                val away = listOf(hydratedRecord(hexId(3), 3uL, "later"))
                chat.applyTimelinePage(TimelinePageFfi(away, true, true), true, updatePagination = true)
                assertEquals(target, chat.editingMessageId)
                assertEquals(other, chat.replyingTo?.messageIdHex)
                chat.applyTimelinePage(TimelinePageFfi(away, false, false), true, updatePagination = true)
                assertNull(chat.editingMessageId)
                assertNull(chat.replyingTo)
                field.finishEdit()
                assertEquals(typed, field.currentValue)
            }
        }

    /** A tombstone from refresh is conclusive even when the message ID is still present in the page. */
    @Test
    fun refreshedTombstoneEndsTheReplyEvenIfTheRowIsStillPresent() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                chat.replyingTo = timelineAppMessage(target)
                val page = TimelinePageFfi(listOf(row.copy(deleted = true)), true, true)
                chat.applyTimelinePage(page, true, updatePagination = true)
                assertNull(chat.replyingTo)
            }
        }

    /** A reply selected before confirmation still follows the event even if the token's row has scrolled away. */
    @Test
    fun removalFollowsTheAcceptedReplyIdentity() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                chat.replyingTo = timelineAppMessage("original-token")
                chat.window.sentReplyIds["original-token"] = target
                chat.removeLive(target)
                assertNull(chat.replyingTo)
            }
        }

    /** A local projection still waiting for MDK and an accepted token awaiting its own row both own their targets. */
    @Test
    fun localSendsSurviveRemovalWhileWaitingForTheirRows() =
        runBlocking {
            withSeededController(listOf(row, second)) { chat ->
                val field = chat.edit()
                chat.replyingTo = timelineAppMessage(other)
                chat.pendingProjectionsAwaitingBridge[target] = row
                chat.acceptedPendingTextOptimisticIds[other] = "token"
                chat.optimisticMessages["msg:token"] =
                    TimelineMessage("msg:token", timelineAppMessage("token"), MessageStatus.Pending)
                chat.noteMessagesGone(setOf(target, other))
                assertEquals(target, chat.editingMessageId)
                assertEquals(other, chat.replyingTo?.messageIdHex)
                assertEquals(typed, field.currentValue)
            }
        }

    /** Mount the same field the screen uses, including a different pre-edit draft. */
    private fun ConversationController.edit(): ComposerTextState {
        beginMessageEdit(target)
        return ComposerTextState(TextFieldValue("draft"), unsavedEdits = unsavedEdits).also {
            it.beginEdit(target, "old")
            it.updateValueFromUser(typed)
        }
    }

    /** Deliver a live removal through the public timeline change handler. */
    private fun ConversationController.removeLive(id: String) {
        applyTimelineChanges(listOf(TimelineMessageChangeFfi.Remove(id, TimelineRemoveReasonFfi.PRUNED)))
    }
}
