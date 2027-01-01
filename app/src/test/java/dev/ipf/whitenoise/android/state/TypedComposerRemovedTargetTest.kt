package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
                val draft = chat.appState.draftSnapshotFor(chat.boundAccountRef, chat.group.groupIdHex)
                assertEquals(typed, draft?.textFieldValue)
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

    /** Selecting text without changing it must not turn the deleted message into an outgoing draft. */
    @Test
    fun selectionAloneRestoresThePreviousDraft() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                chat.beginMessageEdit(target)
                val draft = TextFieldValue("draft")
                val field = ComposerTextState(draft, unsavedEdits = chat.unsavedEdits)
                field.beginEdit(target, "old")
                field.updateValueFromUser(TextFieldValue("old", TextRange(1)))
                chat.removeLive(target)
                assertEquals(draft, field.currentValue)
                assertNull(chat.appState.draftFor(chat.boundAccountRef, chat.group.groupIdHex))
            }
        }

    /** A newer share is the draft owner even when a removed edit had unsaved text. */
    @Test
    fun removalDoesNotOverwriteANewerDraft() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                chat.edit()
                chat.appState.setDraft(chat.boundAccountRef, chat.group.groupIdHex, TextFieldValue("shared"))
                chat.removeLive(target)
                assertEquals("shared", chat.appState.draftFor(chat.boundAccountRef, chat.group.groupIdHex))
            }
        }

    /** The first projection can retire a local send and delete it in the very same event. */
    @Test
    fun deletedFirstEchoReleasesTheOptimisticReply() =
        runBlocking {
            withSeededController(listOf(second)) { chat ->
                chat.acceptedPendingTextOptimisticIds[target] = "token"
                chat.optimisticMessages["msg:token"] =
                    TimelineMessage("msg:token", timelineAppMessage("token"), MessageStatus.Pending)
                chat.replyingTo = timelineAppMessage("token")
                val deleted = row.copy(deleted = true, clientToken = "token")
                val change = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, deleted)
                chat.applyTimelineChanges(listOf(change))
                assertNull(chat.replyingTo)
            }
        }

    /** A sent row may already carry the final ID rather than the original client token. */
    @Test
    fun deletedFirstEchoReleasesARekeyedSentReply() =
        runBlocking {
            withSeededController(listOf(second)) { chat ->
                chat.optimisticMessages["msg:$target"] =
                    TimelineMessage("msg:$target", timelineAppMessage(target), MessageStatus.Sent)
                chat.replyingTo = timelineAppMessage(target)
                val deleted = row.copy(deleted = true, clientToken = "token")
                val change = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, deleted)
                chat.applyTimelineChanges(listOf(change))
                assertNull(chat.optimisticMessages["msg:$target"])
                assertNull(chat.replyingTo)
            }
        }

    /** Clearing an earlier sent draft is not new typing and must not consume the subsequent edit. */
    @Test
    fun previousSendSettlesBeforeEditTargetIsDeleted() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                val app = chat.appState
                val group = chat.group.groupIdHex
                app.setDraft(chat.boundAccountRef, group, TextFieldValue("sending"))
                val token = checkNotNull(app.captureDraftForSend(chat.boundAccountRef, group))
                check(app.composerDraftExpansionBridge.hideForPendingSend(token))
                val field = chat.edit()
                app.clearDraftAfterSuccessfulSend(token, textOnly = true)
                chat.removeLive(target)
                assertEquals(typed, field.currentValue)
                assertEquals(typed, app.draftSnapshotFor(chat.boundAccountRef, group)?.textFieldValue)
            }
        }

    /** A failed attempt cannot shadow the server ID when the later tombstone has no token. */
    @Test
    fun refusedReplyFollowsTheNextConfirmedUploadThroughDeletion() =
        runBlocking {
            withSeededController(listOf(second)) { chat ->
                chat.replyingTo = timelineAppMessage("token")
                assertTrue(chat.replyTargetForSend("token").isFailure)
                val confirmed = row.copy(clientToken = "token")
                val added = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, confirmed)
                chat.applyTimelineChanges(listOf(added))
                assertEquals("token", chat.replyingTo?.messageIdHex)
                val deleted = row.copy(deleted = true)
                val removed = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, deleted)
                chat.applyTimelineChanges(listOf(removed))
                assertNull(chat.replyingTo)
            }
        }

    /** Deletion while a sticker is awaiting admission overrides the sticker's failure rollback. */
    @Test
    fun refusedTaggedSendCannotRestoreADeletedReply() =
        runBlocking {
            withSeededController(listOf(row)) { chat ->
                val account = requireNotNull(chat.boundAccountRef)
                chat.appState.setDraft(account, chat.group.groupIdHex, typed)
                chat.replyingTo = timelineAppMessage(target)
                val send = checkNotNull(chat.showTaggedSend(account, chat.snapshotReply()) { it })
                assertNull(chat.replyingTo)
                chat.removeLive(target)
                var refused = false
                val accepted =
                    chat.submitTaggedSend(send, maySend = { false }, onNotSent = { refused = true }) { error("sent") }
                assertFalse(accepted)
                assertTrue(refused)
                assertNull(chat.replyingTo)
                assertEquals(typed, chat.appState.draftSnapshotFor(account, chat.group.groupIdHex)?.textFieldValue)
            }
        }

    /** A partial page forgets the row but only the subsequent complete page rules out restoring the quote. */
    @Test
    fun hiddenQuoteIsCheckedWhenACompletePageFollowsAPartialPage() =
        runBlocking {
            withSeededController(listOf(row, second)) { chat ->
                val account = requireNotNull(chat.boundAccountRef)
                chat.replyingTo = timelineAppMessage(target)
                val send = checkNotNull(chat.showTaggedSend(account, chat.snapshotReply()) { it })
                chat.applyTimelinePage(TimelinePageFfi(listOf(second), true, true), true, updatePagination = true)
                assertFalse(chat.isMessageKnownGone(target))
                chat.applyTimelinePage(TimelinePageFfi(listOf(second), false, false), true, updatePagination = true)
                val accepted = chat.submitTaggedSend(send, maySend = { false }, onNotSent = {}) { error("sent") }
                assertFalse(accepted)
                assertTrue(chat.isMessageKnownGone(target))
                assertNull(chat.replyingTo)
                assertNull(chat.unsavedEdits.pendingReply)
            }
        }

    /** A returning row is a valid new target but cannot revive the send's earlier selection on refusal. */
    @Test
    fun returningRowCannotRestoreAWithdrawnQuoteOnRefusal() =
        runBlocking {
            val seed = listOf(row, second)
            val script = ScriptedConversationTimelineSubscription(TimelinePageFfi(seed, false, false))
            val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
            withSeededController(seed, subscription = script, runtime = recordingRuntime(sent)) { chat ->
                val account = requireNotNull(chat.boundAccountRef)
                chat.replyingTo = timelineAppMessage(target)
                val send = checkNotNull(chat.showTaggedSend(account, chat.snapshotReply()) { it })
                assertNull(chat.replyingTo)
                script.emitWindow(TimelinePageFfi(listOf(second), false, false))
                awaitConversationCondition {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                    chat.isMessageKnownGone(target)
                }
                script.emitWindow(TimelinePageFfi(seed, false, false))
                awaitConversationCondition {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                    !chat.isMessageKnownGone(target)
                }
                val accepted = chat.submitTaggedSend(send, maySend = { false }, onNotSent = {}) { error("sent") }
                assertFalse(accepted)
                assertNull(chat.replyingTo)
                chat.send(typed.text)
                assertEquals(listOf(typed.text), sent)
            }
        }

    /** Only the real subscription receives these windows. The next native send must be a new text in both cases. */
    @Test
    fun liveWindowsRetireReplyAndEditBeforeTheNextSend() =
        runBlocking {
            for (tombstone in listOf(true, false)) {
                val seed = listOf(row, second)
                val script = ScriptedConversationTimelineSubscription(TimelinePageFfi(seed, false, false))
                val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
                val runtime = recordingRuntime(sent)
                withSeededController(seed, subscription = script, runtime = runtime) { chat ->
                    val field = chat.edit()
                    chat.replyingTo = timelineAppMessage(target)
                    val rows = if (tombstone) listOf(row.copy(deleted = true), second) else listOf(second)
                    script.emitWindow(TimelinePageFfi(rows, false, false))
                    awaitConversationCondition { script.nextWindowCallCount >= 2 }
                    awaitConversationCondition {
                        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
                        chat.editingMessageId == null && chat.replyingTo == null
                    }
                    assertEquals(typed, field.currentValue)
                    chat.send(field.currentValue.text)
                    assertEquals(listOf(typed.text), sent)
                }
            }
        }

    /** Reject any reply send and record only plain text reaching the native boundary. */
    private fun recordingRuntime(sent: MutableList<String>): AppMarmotRuntime {
        val engine =
            ConversationActionFixtures.native { name, args ->
                if (name != "sendTextWithClientToken") throw UnsupportedOperationException(name)
                sent += args[2] as String
                LocalSendAcceptanceFfi(args[3] as String, hexId(4))
            }
        return AppMarmotRuntime("test", engine)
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
