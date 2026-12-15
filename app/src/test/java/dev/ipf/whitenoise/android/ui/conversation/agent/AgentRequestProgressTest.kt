package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentNativeRequestHistory
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.agentModelSettlements
import dev.ipf.whitenoise.android.state.currentAgentModelSession
import dev.ipf.whitenoise.android.state.readAgentRequestHistory
import dev.ipf.whitenoise.android.state.readAgentSettlements
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRequestProgressTest {
    /** A request stays pending through updates and repeat sends until the intended agent settles it. */
    @Test
    fun keepsOneRequestPendingAcrossUpdatesUntilTheIntendedAgentConfirms() {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6).mapNotNull { it.projected }
        val approval = rows.single { it.agentItem?.itemType == "approval" }
        val requestId = "ab".repeat(32)
        val progress = AgentRequestProgress()
        val requests = mutableListOf<String>()
        var complete: (AgentRequestAdmission?) -> Unit = {}
        val sender =
            AgentRequestSender(progress, approval.messageIdHex, approval.sender) { _, token, onCompleted ->
                requests += token
                complete = onCompleted
            }
        val choice = AgentRequest.Choice("c0", "Allow once")
        sender.send(choice)
        assertEquals(AgentRequestStatus.Sending, sender.status)
        sender.send(choice)
        complete(AgentRequestAdmission(requestId))

        val item = requireNotNull(approval.agentItem)
        val fresh = approval.copy(agentItem = item.copy(version = item.version + 1uL))
        val unrelatedAgent = fresh.copy(sender = "66".repeat(32), agentItem = item.copy(settles = listOf(requestId)))
        progress.reconcile(sequenceOf(fresh, unrelatedAgent))
        assertEquals(AgentRequestStatus.AwaitingAgent, sender.status)
        sender.send(choice)
        assertEquals(1, requests.size)

        progress.reconcile(sequenceOf(fresh.copy(agentItem = item.copy(settles = listOf(requestId)))))
        assertEquals(AgentRequestStatus.Idle, sender.status)
    }

    /** Raw replay widens its read to find an old settlement from the intended agent, skipping others. */
    @Test
    fun rawReplayFindsAnOldSettlementFromTheIntendedAgent() =
        runTest {
            val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
            val approval = rows.single { it.projected?.agentItem?.itemType == "approval" }.record
            val requestId = "90".repeat(32)
            val confirmation =
                approval.copy(
                    recordedAt = 1uL,
                    kind = 1009uL,
                    tags = listOf(MessageTagFfi(listOf("settles", requestId))),
                )
            val unrelated = confirmation.copy(sender = "91".repeat(32), recordedAt = 1001uL)
            val invalidated = confirmation.copy(invalidated = true, recordedAt = 1002uL)
            val newer = List(400) { unrelated.copy(messageIdHex = it.toString(16).padStart(64, '0')) }
            val history = listOf(confirmation) + newer + invalidated
            val limits = mutableListOf<UInt>()
            val matches =
                readAgentSettlements(setOf(approval.sender to requestId)) { limit ->
                    limits += limit
                    history.takeLast(limit.toInt())
                }

            assertEquals(listOf(32u, 400u, 800u), limits)
            assertEquals(listOf(confirmation), matches)
            assertEquals(0L, testScheduler.currentTime)
        }

    /** A delayed live reply and a visible session must not start a deep search, even after Send. */
    @Test
    fun liveConfirmationNeedsOnlyOneSmallHistoryPage() =
        runTest {
            val chat = ModelChat()
            val progress = chat.progress
            progress.observeLiveSettlements {
                chat.replay()
                delay(5_000)
                assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(chat.agent)?.status)
                progress.observeModelSettlements(chat.receipt.agentModelSettlements())
                progress.confirm(chat.agent, sequenceOf("request"))
                chat.replay()
                val choice = requireNotNull(progress.modelChange(chat.agent))
                assertEquals(AgentModelChangeStatus.Confirmed, choice.status)
                progress.finishModelPrompt(choice)
                chat.replay()
            }
            assertEquals(AgentRequestStatus.Idle, progress.status(chat.target.rowId))
            assertEquals(listOf(32u), chat.limits)
        }

    /** A generic acknowledgement in the latest page cannot hide a backdated model edit after a stream gap. */
    @Test
    fun missingLiveConfirmationFallsBackToOlderHistory() =
        runTest {
            val chat = ModelChat(withAcknowledgement = true)
            val progress = chat.progress
            progress.watchSettlementStream { progress.observeLiveSettlements { chat.replay() } }
            assertEquals(listOf(32u), chat.limits)
            assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(chat.agent)?.status)
            chat.replay()
            assertEquals(listOf(32u, 32u, 400u, 800u), chat.limits)
            assertEquals(AgentModelChangeStatus.Confirmed, progress.modelChange(chat.agent)?.status)
            assertEquals(AgentRequestStatus.Idle, progress.status(chat.target.rowId))
        }

    /** Settling one agent while another is still sending must keep the new request on the recent page. */
    @Test
    fun streamHandoffPreservesTheNextAgentsPendingChoice() =
        runTest {
            val chat = ModelChat()
            val progress = chat.progress
            val target = AgentRequestTarget("other-row", "other-agent", isSession = true)
            val change = AgentModelChange(target, "other-session", "model", "next", expiresAt = 45_000L)
            val observer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    progress.watchSettlementStream {
                        progress.beginModelChange(change)
                        progress.observeLiveSettlements {
                            progress.observeModelSettlements(chat.receipt.agentModelSettlements())
                            progress.confirm(chat.agent, sequenceOf("request"))
                            awaitCancellation()
                        }
                    }
                }
            assertFalse(progress.hasAdmittedRequests)
            observer.cancelAndJoin()
            progress.admitModelChange(target, change.token, AgentRequestAdmission("second"))
            assertEquals(setOf("second"), progress.requestReplay().recentOnly)
            progress.watchSettlementStream { error("Failed to open") }
            assertTrue(progress.requestReplay().recentOnly.isEmpty())
        }

    /** A visible session with a request, a backdated edit and a more recent generic acknowledgement. */
    internal class ModelChat(
        withAcknowledgement: Boolean = false,
    ) {
        val row = AgentRecordingFixtures.load("codex_approval_allowed", events = 1).single()
        private val session = requireNotNull(row.projected)
        private val item = requireNotNull(session.agentItem)
        private val current = requireNotNull(session.currentAgentModelSession(null))
        val agent = session.sender
        val target = AgentRequestTarget(session.messageIdHex, agent, isSession = true)
        val limits = mutableListOf<UInt>()
        val progress = AgentRequestProgress()
        val request =
            row.record.copy(
                messageIdHex = "request",
                direction = "sent",
                kind = AgentItemReader.REQUEST_KIND,
                tags =
                    listOf(
                        MessageTagFfi(listOf("p", agent)),
                        MessageTagFfi(listOf("e", target.rowId)),
                        MessageTagFfi(listOf("details", """{"action":"set"}""")),
                    ),
            )
        private val settles = MessageTagFfi(listOf("settles", "request"))
        val receipt =
            row.record.copy(
                kind = 1009uL,
                tags =
                    listOf(
                        settles,
                        MessageTagFfi(listOf("session", current.session)),
                        MessageTagFfi(listOf("e", target.rowId)),
                        MessageTagFfi(listOf("v", current.version.toString())),
                        MessageTagFfi(listOf("fields", item.fieldsJson)),
                    ),
            )
        private val generic = row.record.copy(kind = 9uL, tags = listOf(settles))
        private val history =
            if (withAcknowledgement) {
                listOf(receipt) + List(500) { row.record } + generic
            } else {
                List(10_000) { row.record }
            }

        init {
            val change =
                AgentModelChange(target, current.session, requireNotNull(current.model), "t", "request", 45_000L)
            progress.beginModelChange(change, answersUnaddressed = true)
            progress.begin(target.rowId, agent)
            progress.completeAdmission(target.rowId, AgentRequestAdmission("request"))
        }

        /** Re-run the same native selection and reconciliation as a restarted history effect. */
        suspend fun replay() {
            val targets = listOf(target)
            val revision = progress.historyRevision
            val result =
                readAgentRequestHistory(listOf(request), targets, progress.requestReplay()) { limit ->
                    limits += limit
                    history.takeLast(limit.toInt())
                }
            progress.reconcileHistory(result, targets, revision)
        }
    }

    /** The selector can observe the receipt on a session older than the chat viewport. */
    @Test
    fun offScreenSessionConfirmsOnlyTheCurrentSelection() {
        val row = AgentRecordingFixtures.load("codex_approval_allowed", events = 1).single()
        val session = requireNotNull(row.projected)
        val item = requireNotNull(session.agentItem)
        val projected = session.copy(agentItem = item.copy(settles = listOf("request")))
        val read = AgentSelectorRead(AgentItemReader.read(row.record, projected), null, 0uL, projected)
        val current = requireNotNull(read.modelSession())
        val target = AgentRequestTarget(session.messageIdHex, session.sender, isSession = true)
        val change =
            AgentModelChange(target, current.session, requireNotNull(current.model), "token", "request", 45_000L)
        val progress = AgentRequestProgress()
        progress.beginModelChange(change)
        progress.begin(target.rowId, target.agent)
        progress.completeAdmission(target.rowId, AgentRequestAdmission("request"))

        progress.observeSelectorSession(change.copy(token = "older"), read, now = 0L)
        assertEquals(AgentModelChangeStatus.Pending, progress.modelChange(target.agent)?.status)
        progress.observeSelectorSession(change, read, now = 0L)
        assertTrue(requireNotNull(progress.modelChange(target.agent)).allowsPrompt(current, false))
        assertEquals(AgentRequestStatus.Idle, progress.status(target.rowId))
    }

    /** Only the newest request aimed at this session row is outstanding, and settled or untargeted ones are not. */
    @Test
    fun restoresOnlyControlsForTheSameSessionFirstEvent() {
        val session =
            AgentRecordingFixtures
                .load("codex_approval_allowed", events = 6)
                .single { it.projected?.agentItem?.itemType == "session" }
                .record
        val request =
            session.copy(
                messageIdHex = "92".repeat(32),
                recordedAt = 102uL,
                receivedAt = 102uL,
                direction = "sent",
                kind = 1202uL,
                tags =
                    listOf(
                        MessageTagFfi(listOf("p", session.sender)),
                        MessageTagFfi(listOf("e", session.messageIdHex)),
                        MessageTagFfi(listOf("details", """{"action":"new_session"}""")),
                    ),
            )
        val target = AgentRequestTarget(session.messageIdHex, session.sender, isSession = true)
        val newer = target.copy(rowId = "93".repeat(32))
        val earlier = request.copy(messageIdHex = "ff".repeat(32))
        val settlement =
            session.copy(
                kind = 1009uL,
                tags = listOf(MessageTagFfi(listOf("settles", earlier.messageIdHex))),
            )
        val history = AgentNativeRequestHistory(listOf(earlier, request, settlement))

        assertEquals(request.messageIdHex, history.outstanding(target)?.eventId)
        assertNull(history.outstanding(newer))
        val older = request.copy(recordedAt = 101uL, receivedAt = 101uL)
        assertNull(AgentNativeRequestHistory(listOf(earlier, older, settlement)).outstanding(target))
        val legacy = request.copy(tags = request.tags.filterNot { it.values.firstOrNull() == "e" })
        assertNull(AgentNativeRequestHistory(listOf(legacy)).outstanding(target))
    }

    /** An agent's final chat message can settle an accepted request, unless that message is deleted. */
    @Test
    fun finalMessageCanConfirmAnAcceptedRequest() {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed").mapNotNull { it.projected }
        val words = rows.last { it.agentItem == null && it.sender == AgentRecordingFixtures.AGENT_ID }
        val turn = rows.single { it.agentItem?.itemType == "turn" }
        val progress = AgentRequestProgress()
        val requestId = "cd".repeat(32)
        progress.begin(turn.messageIdHex, turn.sender)
        progress.completeAdmission(turn.messageIdHex, AgentRequestAdmission(requestId))

        val confirmation = words.copy(tags = words.tags + MessageTagFfi(listOf("settles", requestId)))
        progress.reconcile(sequenceOf(confirmation.copy(deleted = true)))
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(turn.messageIdHex))
        progress.reconcile(sequenceOf(confirmation))
        assertEquals(AgentRequestStatus.Idle, progress.status(turn.messageIdHex))
    }

    /** A reopened chat shows a sent answer as awaiting until the agent itself settles it. */
    @Test
    fun reopeningRestoresDurableAnswerUntilAnAuthenticatedRawEditSettlesIt() {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        val approval = rows.single { it.projected?.agentItem?.itemType == "approval" }.record
        val target = AgentRequestTarget(approval.messageIdHex, approval.sender)
        val request =
            approval.copy(
                messageIdHex = "a1".repeat(32),
                direction = "sent",
                kind = 1202uL,
                tags =
                    listOf(
                        MessageTagFfi(listOf("p", approval.sender)),
                        MessageTagFfi(listOf("e", approval.messageIdHex)),
                        MessageTagFfi(listOf("details", """{"action":"choice","choice":"c0"}""")),
                    ),
            )
        val settlement =
            approval.copy(
                messageIdHex = "a2".repeat(32),
                kind = 1009uL,
                tags = listOf(MessageTagFfi(listOf("settles", request.messageIdHex))),
            )
        val progress = AgentRequestProgress()
        progress.reconcileHistory(
            AgentNativeRequestHistory(listOf(request, settlement.copy(sender = "a3".repeat(32)))),
            listOf(target),
            progress.historyRevision,
        )
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(target.rowId))
        val oldReadRevision = progress.historyRevision
        val settledHistory = AgentNativeRequestHistory(listOf(request, settlement))
        progress.reconcileHistory(settledHistory, listOf(target), oldReadRevision)
        assertEquals(AgentRequestStatus.Idle, progress.status(target.rowId))
        progress.reconcileHistory(AgentNativeRequestHistory(listOf(request)), listOf(target), oldReadRevision)
        assertEquals(AgentRequestStatus.Idle, progress.status(target.rowId))

        progress.begin(target.rowId, target.agent)
        progress.completeAdmission(target.rowId, AgentRequestAdmission(request.messageIdHex))
        val invalidated = AgentNativeRequestHistory(listOf(request.copy(invalidated = true)))
        val failed = progress.reconcileHistory(invalidated, listOf(target), progress.historyRevision)
        assertTrue(failed)
        assertFalse(progress.reject(setOf(request.messageIdHex)))
        assertEquals(AgentRequestStatus.Idle, progress.status(target.rowId))
    }
}
