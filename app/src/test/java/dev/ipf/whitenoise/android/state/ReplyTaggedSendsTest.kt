package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.ui.conversation.PollDraft
import dev.ipf.whitenoise.android.ui.conversation.createPollAction
import dev.ipf.whitenoise.android.ui.conversation.stickerSheetAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Polls and stickers sent while replying carry MDK's reply tags and clear only the reply they carried. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ReplyTaggedSendsTest {
    /** The tags match MDK's own text reply, and only a lowercase 32-byte hex event id is accepted. */
    @Test
    fun replyTagsMatchTheTextReplyShape() {
        assertEquals(REPLY_TAGS, replyMessageTags(MESSAGE_ID))
        assertTrue(isPublishableReplyTarget(MESSAGE_ID))
        listOf(PENDING_ID, MESSAGE_ID.dropLast(2), MESSAGE_ID.uppercase(), "zz".repeat(32)).forEach { target ->
            assertFalse(isPublishableReplyTarget(target))
            assertThrows(IllegalArgumentException::class.java) { replyMessageTags(target) }
        }
    }

    /** A poll created while replying goes through the tagged call on the pinned account and ends the reply. */
    @Test
    fun pollReplyCarriesTheReplyTagsAndClearsTheReply() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(MESSAGE_ID)
            assertTrue(controller.createLunchPoll())
            val (name, args) = recorder.sends.single()
            assertEquals("submitTaggedPoll", name)
            assertEquals(listOf(TARGET_REF, GROUP_ID, "Lunch?", listOf("Soup", "Salad")), args.take(4))
            assertEquals(REPLY_TAGS, args[POLL_TAGS_INDEX])
            assertTrue((args.last() as String).isNotBlank())
            assertNull(controller.replyingTo)
        }

    /** Without a reply selected, the poll carries no extra tags. */
    @Test
    fun pollWithoutAReplySendsNoTags() =
        runTest {
            val recorder = SendRecorder()
            assertTrue(controller(appState(recorder.engine)).createLunchPoll())
            assertEquals(emptyList<List<String>>(), recorder.onlyTags())
        }

    /** A sticker sent while replying goes through the tagged call with the sticker's reference. */
    @Test
    fun stickerReplyCarriesTheReplyTagsAndClearsTheReply() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(MESSAGE_ID)
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            val (name, args) = recorder.sends.single()
            assertEquals("submitTaggedSticker", name)
            assertEquals(
                listOf(TARGET_REF, GROUP_ID, StickerRefFfi(PACK, "wave", "ab".repeat(32)), REPLY_TAGS),
                args.take(4),
            )
            assertTrue((args[4] as String).isNotBlank())
            assertNull(controller.replyingTo)
        }

    /** A reply picked while MDK is still sending stays selected, and the send keeps its own target. */
    @Test
    fun aReplyPickedDuringTheSendIsKept() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(MESSAGE_ID)
            val newer = record(OTHER_ID)
            recorder.onSend = { controller.replyingTo = newer }
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals(REPLY_TAGS, recorder.onlyTags())
            assertSame(newer, controller.replyingTo)
        }

    /** The reply of a sticker that failed does not come back over one picked during the send. */
    @Test
    fun aReplyPickedDuringAFailedSendIsKept() =
        runTest {
            val recorder = SendRecorder(failure = IllegalStateException("refused"))
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(MESSAGE_ID)
            val newer = record(OTHER_ID)
            recorder.onSend = { controller.replyingTo = newer }
            assertFalse(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertSame(newer, controller.replyingTo)
        }

    /** A sticker or poll reply to a message still sending sends nothing, says so, and keeps the reply selected. */
    @Test
    fun replyToAnUnsentMessageIsNeverPublished() =
        runTest {
            val attempts =
                listOf<suspend ConversationController.() -> Boolean>(
                    { sendSticker(STICKER, snapshotReply()) },
                    { createLunchPoll() },
                )
            attempts.forEach { attempt ->
                val recorder = SendRecorder()
                val state = appState(recorder.engine)
                val controller = controller(state)
                controller.timeline = listOf(localSend(record(PENDING_ID), MessageStatus.Pending))
                val pending = record(PENDING_ID)
                controller.replyingTo = pending
                assertFalse(controller.replyAllowsTaggedSend())
                assertFalse(attempt(controller))
                assertEquals(AppText.Resource(R.string.reply_target_not_sent), state.toast?.title)
                assertEquals(emptyList<Pair<String, List<Any?>>>(), recorder.sends)
                assertSame(pending, controller.replyingTo)
            }
        }

    /** A reply captured while its message was still sending goes out with the event id that message has by then. */
    @Test
    fun aReplyCapturedBeforeItsTargetWasAcceptedUsesTheEventId() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.timeline = listOf(localSend(record(PENDING_ID), MessageStatus.Pending))
            controller.replyingTo = record(PENDING_ID)
            val reply = controller.snapshotReply()
            controller.timeline = listOf(localSend(record(MESSAGE_ID), MessageStatus.Sent))
            assertTrue(controller.sendSticker(STICKER, reply))
            assertEquals(REPLY_TAGS, recorder.onlyTags())
            assertNull(controller.replyingTo)
        }

    /** Once the replied-to send is accepted, its row's event id replaces the client token the reply kept. */
    @Test
    fun replyToAnAcceptedSendUsesItsEventId() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(PENDING_ID)
            controller.timeline = listOf(localSend(record(MESSAGE_ID), MessageStatus.Sent))
            assertTrue(controller.replyAllowsTaggedSend())
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals(REPLY_TAGS, recorder.onlyTags())
            assertNull(controller.replyingTo)
        }

    /** A projected row that carries the reply's client token also resolves it, without the row identity. */
    @Test
    fun replyToAProjectedSendUsesItsClientToken() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            controller.replyingTo = record(PENDING_ID)
            controller.timeline =
                listOf(
                    TimelineMessage(
                        id = "msg:$MESSAGE_ID",
                        record = record(MESSAGE_ID),
                        status = MessageStatus.Sent,
                        projected = projected(MESSAGE_ID, clientToken = PENDING_ID),
                    ),
                )
            assertTrue(controller.replyAllowsTaggedSend())
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals(REPLY_TAGS, recorder.onlyTags())
        }

    /** A failed send reports the failure and leaves the reply in place for another try. */
    @Test
    fun failedStickerKeepsTheReply() =
        runTest {
            val recorder = SendRecorder(failure = IllegalStateException("relay refused"))
            val state = appState(recorder.engine)
            val controller = controller(state)
            val selected = record(MESSAGE_ID)
            controller.replyingTo = selected
            assertFalse(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals("submitTaggedSticker", recorder.sends.single().first)
            assertSame(selected, controller.replyingTo)
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            assertNotNull(state.toast)
        }

    /** When MDK can't say whether it took the sticker, it stays Pending, because another send could show it twice. */
    @Test
    fun aStickerOfUnknownDeliveryStaysPending() =
        runTest {
            val recorder = SendRecorder(MarmotKitException.Runtime("lost answer")) { error("status unavailable") }
            val state = appState(recorder.engine)
            val controller = controller(state)
            controller.replyingTo = record(MESSAGE_ID)
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals(1, recorder.sends.size)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertNull(controller.replyingTo)
            assertNull(state.toast)
        }

    /** While another action holds the commit lock, the sticker is already in the chat as Pending with its reply. */
    @Test
    fun stickerIsPendingInTheChatWhileTheCommitLockIsHeld() =
        runTest {
            val recorder = SendRecorder()
            val state = appState(recorder.engine)
            val controller = controller(state)
            controller.replyingTo = record(MESSAGE_ID)
            withHeldCommitLock(state) { release ->
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.sendSticker(STICKER, controller.snapshotReply())
                    }
                val row = controller.timeline.single()
                assertEquals(MessageStatus.Pending, row.status)
                assertEquals(StickerRefFfi(PACK, "wave", "ab".repeat(32)), row.record.sticker)
                assertEquals(REPLY_TAGS, row.record.tags.map { it.values })
                assertNull(controller.replyingTo)
                assertEquals(emptyList<Pair<String, List<Any?>>>(), recorder.sends)
                release()
                assertTrue(send.await())
            }
            val token = recorder.sends.single().second[4]
            assertEquals("msg:$token", controller.timeline.single().id)
        }

    /** Deleting a sticker that waits for the commit lock removes it at once, and it never reaches MDK. */
    @Test
    fun aStickerDeletedWhileWaitingIsNeverSent() =
        runTest {
            val recorder = SendRecorder()
            val state = appState(recorder.engine)
            val controller = controller(state)
            withHeldCommitLock(state) { release ->
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.sendSticker(STICKER, controller.snapshotReply())
                    }
                val row = controller.timeline.single().record
                assertTrue(controller.deleteCapabilityFor(row).canDeleteForEveryone)
                val delete = async(start = CoroutineStart.UNDISPATCHED) { controller.deleteMessage(row) }
                assertTrue("the delete must not wait for the lock", delete.isCompleted)
                assertTrue(delete.await())
                assertEquals(emptyList<TimelineMessage>(), controller.timeline)
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            assertEquals(emptyList<Pair<String, List<Any?>>>(), recorder.sends)
            assertNull(state.toast)
        }

    /** A sticker deleted through the chat's next controller stays deleted, also after many other cancels. */
    @Test
    fun aStickerDeletedFromAReopenedChatIsNeverSent() =
        runTest {
            val recorder = SendRecorder()
            val state = appState(recorder.engine)
            val controller = controller(state)
            withHeldCommitLock(state) { release ->
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.sendSticker(STICKER, controller.snapshotReply())
                    }
                val row = controller.timeline.single().record
                assertTrue(controller(state).deleteMessage(row))
                repeat(MAX_CANCELLED_SEND_TOMBSTONES + 1) {
                    controller.optimisticSendPhases["msg:other-$it"] = OptimisticSendPhase.CANCELLED
                }
                controller.trimCancelledSendTombstones()
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<Pair<String, List<Any?>>>(), recorder.sends)
        }

    /** A sticker deleted while it waits stays deleted when the user switches account before its turn comes. */
    @Test
    fun aStickerDeletedBeforeAnAccountSwitchIsNeverSent() =
        runTest {
            val recorder = SendRecorder()
            val state = appState(recorder.engine)
            val controller = controller(state)
            withHeldCommitLock(state) { release ->
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.sendSticker(STICKER, controller.snapshotReply())
                    }
                assertTrue(controller.deleteMessage(controller.timeline.single().record))
                state.endMediaSessionSends(endedAccount = null)
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<Pair<String, List<Any?>>>(), recorder.sends)
        }

    /** A send cancelled after MDK took the sticker keeps its row, also when the user deletes it during the check. */
    @Test
    fun aStickerMdkTookBeforeTheCancelStaysPending() =
        runTest {
            val submitted = CompletableDeferred<Continuation<*>>()
            val checking = CompletableDeferred<Unit>()
            val answer = CountDownLatch(1)
            val engine =
                native { name, args ->
                    when (name) {
                        "submitTaggedSticker" -> {
                            submitted.complete(args.last() as Continuation<*>)
                            COROUTINE_SUSPENDED
                        }
                        "localSendStatus" -> {
                            checking.complete(Unit)
                            check(answer.await(ANSWER_WAIT_SECONDS, TimeUnit.SECONDS))
                            LocalSendStatusFfi.EngineOwned(OTHER_ID)
                        }
                        else -> error("Unused native test call: $name")
                    }
                }
            val controller = controller(appState(engine))
            controller.replyingTo = record(MESSAGE_ID)
            val send = launch { controller.sendSticker(STICKER, controller.snapshotReply()) }
            val call = submitted.await()
            send.cancel()
            // A cancelled native call ends without its answer, as a real one does.
            call.resumeWith(Result.failure<Nothing>(CancellationException()))
            checking.await()
            val row = controller.timeline.single().record
            val delete = async(start = CoroutineStart.UNDISPATCHED) { controller.cancelOptimisticSendResult(row) }
            answer.countDown()
            send.join()
            assertTrue("a sticker that goes out was not deleted", delete.await().isFailure)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            assertNull(controller.replyingTo)
        }

    /** MDK's own row takes the pending sticker's place by its client token, so the chat shows one sticker. */
    @Test
    fun theProjectedStickerReplacesItsPendingRow() =
        runTest {
            val recorder = SendRecorder()
            val controller = controller(appState(recorder.engine))
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            val token = recorder.sends.single().second[4] as String
            val own = projected(OTHER_ID, token).copy(plaintext = "", sticker = StickerKey.from(STICKER).ref)
            controller.upsertProjectedRecord(own, reconcileOptimistic = true)
            controller.publishTimelineFromIndexes()
            val row = controller.timeline.single()
            assertEquals(OTHER_ID, row.record.messageIdHex)
        }

    /** A lost admission response is resolved from MDK ownership without submitting the sticker twice. */
    @Test
    fun interruptedAdmissionRecoversTheStickerUnderItsToken() =
        runTest {
            var admittedToken: String? = null
            var admissions = 0
            val engine =
                native { name, args ->
                    when (name) {
                        "submitTaggedSticker" -> {
                            admissions++
                            admittedToken = args[4] as String
                            val failure = MarmotKitException.Runtime("lost admission response")
                            (args.last() as Continuation<*>).resumeWith(Result.failure<Nothing>(failure))
                            COROUTINE_SUSPENDED
                        }
                        "localSendStatus" -> {
                            checkNotNull(admittedToken)
                            assertEquals(listOf(TARGET_REF, GROUP_ID, admittedToken), args.take(3))
                            LocalSendStatusFfi.EngineOwned(OTHER_ID)
                        }
                        else -> error("Unused native test call: $name")
                    }
                }
            val state = appState(engine)
            val controller = controller(state)
            controller.replyingTo = record(MESSAGE_ID)
            assertTrue(controller.sendSticker(STICKER, controller.snapshotReply()))
            assertEquals(1, admissions)
            assertNull(controller.replyingTo)
            assertNull(state.toast)
        }

    /** Create poll and Stickers are offered with no reply and with a reply to a message that has an event id. */
    @Test
    fun menuActionsAreOfferedForAPublishableReply() =
        runTest {
            val controller = controller(appState(SendRecorder().engine))
            assertSame(OPEN, controller.createPollAction(OPEN))
            assertSame(OPEN, controller.stickerSheetAction(OPEN))
            controller.replyingTo = record(MESSAGE_ID)
            assertSame(OPEN, controller.createPollAction(OPEN))
            assertSame(OPEN, controller.stickerSheetAction(OPEN))
        }

    /** Both actions hide while the reply has only a client token, and return once that send is accepted. */
    @Test
    fun menuActionsWaitForTheReplyTargetToBeAccepted() =
        runTest {
            val controller = controller(appState(SendRecorder().engine))
            controller.timeline = listOf(localSend(record(PENDING_ID), MessageStatus.Pending))
            controller.replyingTo = record(PENDING_ID)
            assertNull(controller.createPollAction(OPEN))
            assertNull(controller.stickerSheetAction(OPEN))
            controller.timeline = listOf(localSend(record(MESSAGE_ID), MessageStatus.Sent))
            assertSame(OPEN, controller.createPollAction(OPEN))
            assertSame(OPEN, controller.stickerSheetAction(OPEN))
        }

    /** An edit hides Stickers, since a sticker cannot join an existing message, but leaves Create poll. */
    @Test
    fun stickersHideDuringAnEdit() =
        runTest {
            val controller = controller(appState(SendRecorder().engine))
            controller.editingMessageId = MESSAGE_ID
            assertNull(controller.stickerSheetAction(OPEN))
            assertSame(OPEN, controller.createPollAction(OPEN))
        }

    /** Creates the two-option lunch poll, replying to whatever the composer has selected. */
    private suspend fun ConversationController.createLunchPoll(): Boolean =
        startPoll(PollDraft("Lunch?", listOf("Soup", "Salad")), snapshotReply())?.invoke() ?: false

    /** MDK's projection of the user's own send [id], admitted under [clientToken]. */
    private fun projected(
        id: String,
        clientToken: String,
    ) = stateBTimelineRecord().copy(
        clientToken = clientToken,
        messageIdHex = id,
        sourceMessageIdHex = id,
        direction = "sent",
        groupIdHex = GROUP_ID,
        sender = "e5".repeat(32),
        plaintext = "Original",
        contentTokens = EMPTY_MARKDOWN,
        sourceEpoch = 1uL,
    )

    /** A row of the user's own send started under [PENDING_ID], now showing [record] in [status]. */
    private fun localSend(
        record: AppMessageRecordFfi,
        status: MessageStatus,
    ) = TimelineMessage(
        id = "msg:${record.messageIdHex}",
        record = record,
        status = status,
        presentationId = "msg:$PENDING_ID",
    )

    /** Runs [block] while another action holds the group's commit lock, until [block] calls its release. */
    private suspend fun TestScope.withHeldCommitLock(
        state: WhiteNoiseAppState,
        block: suspend (release: () -> Unit) -> Unit,
    ) {
        val held = CompletableDeferred<Unit>()
        val holder =
            launch(start = CoroutineStart.UNDISPATCHED) {
                state.withGroupCommitLock(TARGET_REF, GROUP_ID) { held.await() }
            }
        block { held.complete(Unit) }
        holder.join()
    }

    /** Records poll and sticker sends and answers them with [failure] or success, and then with [status]. */
    private class SendRecorder(
        private val failure: Throwable? = null,
        private val status: () -> LocalSendStatusFfi? = { null },
    ) {
        /** Recorded on the native thread and read on the test thread, so copy-on-write. */
        val sends = CopyOnWriteArrayList<Pair<String, List<Any?>>>()

        /** Runs inside the native send, before it returns, as a user acting while MDK is still sending would. */
        var onSend: () -> Unit = {}
        val engine =
            native { name, args ->
                if (name == "localSendStatus") return@native status()
                if (name !in SEND_CALLS) throw UnsupportedOperationException("Unused native test call: $name")
                sends += name to args.dropLast(1)
                onSend()
                failure?.let { throw it }
                LocalSendAcceptanceFfi(args[args.lastIndex - 1] as String, OTHER_ID)
            }

        /** The tags argument of the only recorded send, which both calls take right before the token. */
        fun onlyTags(): Any? = sends.single().second.let { it[it.lastIndex - 1] }
    }

    private companion object {
        val SEND_CALLS = setOf("submitTaggedPoll", "submitTaggedSticker")
        const val POLL_TAGS_INDEX = 6
        val OPEN: () -> Unit = {}
        val OTHER_ID = "d4".repeat(32)
        const val ANSWER_WAIT_SECONDS = 10L
        const val PENDING_ID = "6f1d2a3b-0c4d-4e5f-8a9b-0c1d2e3f4a5b"
        val REPLY_TAGS = listOf(listOf("e", MESSAGE_ID), listOf("q", MESSAGE_ID))
        val PACK = "30031:${"cd".repeat(32)}:pack"
        val EMPTY_MARKDOWN =
            MarkdownDocumentFfi(truncated = false, blocks = emptyList(), blankLinesBefore = ByteArray(0))
        val STICKER =
            StickerFfi(
                PACK,
                "wave",
                "https://example.invalid/wave.webp",
                "ab".repeat(32),
                "image/webp",
                null,
                null,
                null,
                null,
            )

        /** A received chat message with [id], the shape the composer keeps as its reply selection. */
        fun record(id: String) =
            stateBMessageRecord().copy(
                messageIdHex = id,
                direction = "received",
                groupIdHex = GROUP_ID,
                sender = "f6".repeat(32),
                plaintext = "Original",
                contentTokens = EMPTY_MARKDOWN,
                sourceEpoch = 1uL,
            )
    }
}
