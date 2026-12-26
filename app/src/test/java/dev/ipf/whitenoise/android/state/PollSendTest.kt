package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.appState
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.controller
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.native
import dev.ipf.whitenoise.android.ui.conversation.PollDeadlineSelection
import dev.ipf.whitenoise.android.ui.conversation.PollDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** A posted poll is in the chat at once, goes out once, and comes back as a draft only when it surely was not sent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class PollSendTest {
    /** While another action holds the commit lock, the poll is already in the chat, and it goes out as drafted. */
    @Test
    fun pollIsPendingInTheChatWhileTheCommitLockIsHeld() =
        runTest {
            val engine = PollEngine()
            val state = appState(engine.marmot)
            val controller = controller(state)
            controller.replyingTo = record(MESSAGE_ID)
            val newer = record("d5".repeat(32))
            withHeldCommitLock(state, controller) { release, send ->
                val row = controller.timeline.single()
                assertEquals(MessageStatus.Pending, row.status)
                assertTrue(MessageProjector.isPollKind(row.record.kind))
                assertEquals("Lunch?", row.poll?.question)
                assertEquals(listOf("Soup", "Salad"), row.poll?.options?.map { it.label })
                assertNull("the reply leaves the composer with the poll", controller.replyingTo)
                assertEquals(emptyList<List<Any?>>(), engine.submissions)
                controller.replyingTo = newer
                release()
                assertTrue(send.await())
            }
            assertSame("a reply picked after the tap stays", newer, controller.replyingTo)
            val sent = engine.submissions.single()
            val reply = listOf(listOf("e", MESSAGE_ID), listOf("q", MESSAGE_ID))
            assertEquals(
                listOf(TARGET_REF, GROUP_ID, "Lunch?", listOf("Soup", "Salad"), PollTypeFfi.MULTIPLE_CHOICE, null),
                sent.take(6),
            )
            assertEquals(reply, sent[6])
            assertEquals("msg:${sent[7]}", controller.timeline.single().id)
        }

    /** A poll that waits for the lock still stays open for the time the user chose, counted from its submission. */
    @Test
    fun waitingForTheLockDoesNotShortenThePoll() =
        runTest {
            var now = 1_000_000L
            val engine = PollEngine()
            val state = appState(engine.marmot)
            val controller = controller(state, clockMillis = { now })
            val draft = DRAFT.copy(deadline = PollDeadlineSelection(presetSeconds = POLL_FIVE_MINUTES_SECONDS))
            withHeldCommitLock(state, controller, draft) { release, send ->
                now += 60_000L
                release()
                assertTrue(send.await())
            }
            assertEquals(1_000uL + 60uL + 300uL, engine.submissions.single()[5])
        }

    /** A poll MDK refused leaves the chat, says so, and is kept exactly as drafted for the next Create poll. */
    @Test
    fun aRefusedPollIsKeptAsADraft() =
        runTest {
            val engine = PollEngine(failure = MarmotKitException.Runtime("refused"))
            val state = appState(engine.marmot)
            val controller = controller(state)
            val selected = record(MESSAGE_ID)
            controller.replyingTo = selected
            assertFalse(controller.post())
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            assertEquals(listOf(DRAFT), controller.unsentDrafts())
            assertSame(selected, controller.replyingTo)
            assertEquals(AppText.Resource(R.string.poll_create_failed), state.toast?.title)
            assertEquals(AppText.Resource(R.string.poll_create_failed_kept), state.toast?.detail)
        }

    /** Two polls that are both refused are both kept, so neither notice promises a draft that is gone. */
    @Test
    fun everyRefusedPollIsKept() =
        runTest {
            val controller = controller(appState(PollEngine(MarmotKitException.Runtime("refused")).marmot))
            val second = DRAFT.copy(question = "Dinner?")
            assertFalse(controller.post())
            assertFalse(controller.post(second))
            assertEquals(listOf(DRAFT, second), controller.unsentDrafts())
        }

    /** MDK's answer that it holds no such poll settles it, also when the error reads like a relay's. */
    @Test
    fun aPollMdkNeverTookIsKeptWhateverTheError() =
        runTest {
            listOf(MarmotKitException.TransportClosed(), MarmotKitException.Runtime("send event timed out")).forEach {
                val controller = controller(appState(PollEngine(failure = it).marmot))
                assertFalse(controller.post())
                assertEquals(emptyList<TimelineMessage>(), controller.timeline)
                assertEquals(listOf(DRAFT), controller.unsentDrafts())
            }
        }

    /** A poll refused after its account signed out stays forgotten: no draft comes back and no notice shows. */
    @Test
    fun aPollRefusedAfterSignOutIsNotKept() =
        runTest {
            val state = appState(PollEngine(MarmotKitException.Runtime("signed out")).marmot)
            val controller = controller(state)
            withHeldCommitLock(state, controller) { release, send ->
                state.endMediaSessionSends(endedAccount = TARGET_REF)
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<PollDraft>(), controller.unsentDrafts())
            assertNull(state.toast)
        }

    /** A poll that waits for the lock is still in its chat after an account switch, and goes out once. */
    @Test
    fun aWaitingPollStaysInItsChatAcrossAnAccountSwitch() =
        runTest {
            val engine = PollEngine()
            val state = appState(engine.marmot)
            val controller = controller(state)
            withHeldCommitLock(state, controller) { release, send ->
                state.endMediaSessionSends(endedAccount = null)
                val row = pendingRows(state).single()
                assertEquals("Lunch?", row.poll?.question)
                release()
                assertTrue(send.await())
            }
            assertEquals(1, engine.submissions.size)
        }

    /** A chat reopened while its poll waited for the lock drops the row too when the poll is refused. */
    @Test
    fun aRefusedPollLeavesTheChatReopenedWhileItWaited() =
        runTest {
            val state = appState(PollEngine(MarmotKitException.Runtime("refused")).marmot)
            val controller = controller(state)
            withHeldCommitLock(state, controller) { release, send ->
                val reopened = controller(state)
                state.attachConversationController(reopened)
                reopened.publishTimelineFromIndexes()
                assertEquals(MessageStatus.Pending, reopened.timeline.single().status)
                release()
                assertFalse(send.await())
                assertEquals(emptyList<TimelineMessage>(), reopened.timeline)
            }
        }

    /** When MDK has the poll or can't say whether it took it, posting again could create a second one. */
    @Test
    fun aPollOfUnknownDeliveryStaysPendingAndIsNotOfferedAgain() =
        runTest {
            val unknown =
                listOf(
                    PollEngine(
                        failure = MarmotKitException.Runtime("lost answer"),
                        status = { throw MarmotKitException.Runtime("status unavailable") },
                    ),
                    PollEngine(
                        failure = MarmotKitException.Runtime("lost answer"),
                        status = { LocalSendStatusFfi.EngineOwned(MESSAGE_ID) },
                    ),
                )
            unknown.forEach { engine ->
                val state = appState(engine.marmot)
                val controller = controller(state)
                assertTrue(controller.post())
                assertEquals(1, engine.submissions.size)
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                assertEquals(emptyList<PollDraft>(), controller.unsentDrafts())
                assertNull(state.toast)
                state.endMediaSessionSends(endedAccount = null)
                assertEquals("an account switch keeps its row", 1, pendingRows(state).size)
            }
        }

    /** A poll that never reached MDK is a definite failure, even while MDK can't answer anything. */
    @Test
    fun aPollStoppedBeforeMdkIsKeptAsADraft() =
        runTest {
            val engine = PollEngine(status = { error("status must not be asked") })
            val state = appState(engine.marmot)
            val controller = controller(state)
            withHeldCommitLock(state, controller) { release, send ->
                controller.applyGroupStateForTest(controller.group.copy(disbanded = true))
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<List<Any?>>(), engine.submissions)
            assertEquals(listOf(DRAFT), controller.unsentDrafts())
        }

    /** Deleting a poll that waits for the lock takes it back for good, without offering it again. */
    @Test
    fun aPollDeletedWhileWaitingIsNeverSentOrKept() =
        runTest {
            val engine = PollEngine()
            val state = appState(engine.marmot)
            val controller = controller(state)
            withHeldCommitLock(state, controller) { release, send ->
                assertTrue(controller.deleteMessage(controller.timeline.single().record))
                assertEquals(emptyList<TimelineMessage>(), controller.timeline)
                release()
                assertFalse(send.await())
            }
            assertEquals(emptyList<List<Any?>>(), engine.submissions)
            assertEquals(emptyList<PollDraft>(), controller.unsentDrafts())
            assertNull(state.toast)
        }

    /** MDK's own row takes the pending poll's place by its client token, and its poll replaces the local one. */
    @Test
    fun theProjectedPollReplacesItsPendingRow() =
        runTest {
            val engine = PollEngine()
            val state = appState(engine.marmot)
            val controller = controller(state)
            assertTrue(controller.post())
            val local = checkNotNull(controller.timeline.single().poll)
            val confirmed = local.copy(options = local.options.map { it.copy(id = "native-${it.id}") })
            val own =
                stateBTimelineRecord().copy(
                    clientToken = engine.submissions.single().last() as String,
                    messageIdHex = MESSAGE_ID,
                    sourceMessageIdHex = MESSAGE_ID,
                    direction = "sent",
                    groupIdHex = GROUP_ID,
                    plaintext = "Lunch?",
                    contentTokens = EMPTY_MARKDOWN_DOCUMENT,
                    kind = MessageProjector.KindPoll,
                    poll = confirmed,
                )
            controller.upsertProjectedRecord(own, reconcileOptimistic = true)
            controller.publishTimelineFromIndexes()
            val row = controller.timeline.single()
            assertEquals(MESSAGE_ID, row.record.messageIdHex)
            assertEquals(confirmed, row.poll)
            state.endMediaSessionSends(endedAccount = null)
            assertEquals("MDK's row no longer holds the chat", emptyList<TimelineMessage>(), pendingRows(state))
        }

    /** Posts [draft] and waits until its submission ends. */
    private suspend fun ConversationController.post(draft: PollDraft = DRAFT) = startPoll(draft, snapshotReply())!!()

    /** What Create poll offers again in this chat, oldest first. */
    private fun ConversationController.unsentDrafts() = retainedPollVotes().unsentPolls.map { it.draft }

    /** Posts [draft] while another action holds the group's commit lock, until [block] calls its release. */
    private suspend fun TestScope.withHeldCommitLock(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        draft: PollDraft = DRAFT,
        block: suspend (release: () -> Unit, send: Deferred<Boolean>) -> Unit,
    ) {
        val held = CompletableDeferred<Unit>()
        val holder =
            launch(start = CoroutineStart.UNDISPATCHED) {
                state.withGroupCommitLock(TARGET_REF, GROUP_ID) { held.await() }
            }
        val submit = checkNotNull(controller.startPoll(draft, controller.snapshotReply()))
        block({ held.complete(Unit) }, async(start = CoroutineStart.UNDISPATCHED) { submit() })
        holder.join()
    }

    /** The rows this chat keeps for sends MDK has not projected yet. */
    private fun pendingRows(state: WhiteNoiseAppState): List<TimelineMessage> {
        val rows = state.retainedConversationStates.optimisticMessages(TARGET_REF, GROUP_ID)
        return rows.values.toList()
    }

    /** An ordinary message of the group, used as a reply target. */
    private fun record(id: String): AppMessageRecordFfi =
        TimelineProjector.toAppMessageRecord(stateBTimelineRecord().copy(messageIdHex = id, groupIdHex = GROUP_ID))

    /** MDK's poll submission: accepts it, or fails with [failure] and then answers [status] when asked about it. */
    private class PollEngine(
        private val failure: MarmotKitException? = null,
        private val status: () -> LocalSendStatusFfi? = { null },
    ) {
        /** The arguments of each submission. Written on the native thread, so copy-on-write. */
        val submissions = CopyOnWriteArrayList<List<Any?>>()
        val marmot =
            native { name, args ->
                when (name) {
                    "submitTaggedPoll" -> {
                        submissions += args.dropLast(1)
                        if (failure == null) {
                            LocalSendAcceptanceFfi(args[args.lastIndex - 1] as String, MESSAGE_ID)
                        } else {
                            (args.last() as Continuation<*>).resumeWith(Result.failure<Nothing>(failure))
                            COROUTINE_SUSPENDED
                        }
                    }
                    "localSendStatus" -> status()
                    else -> throw UnsupportedOperationException("Unused native test call: $name")
                }
            }
    }

    private companion object {
        val DRAFT = PollDraft("Lunch?", listOf("Soup", "Salad"), multiple = true)
    }
}
