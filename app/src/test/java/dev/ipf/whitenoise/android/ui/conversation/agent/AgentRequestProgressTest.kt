package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AGENT_REPLY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.AgentNativeRequestHistory
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.AgentRequestTarget
import dev.ipf.whitenoise.android.state.readAgentSettlements
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        val progress = AgentRequestProgress { 0L }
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
    fun rawReplayFindsAnOldSettlementFromTheIntendedAgent() {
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

        assertEquals(listOf(400u, 800u), limits)
        assertEquals(listOf(confirmation), matches)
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
        val progress = AgentRequestProgress { 0L }
        val requestId = "cd".repeat(32)
        progress.begin(turn.messageIdHex, turn.sender)
        progress.completeAdmission(turn.messageIdHex, AgentRequestAdmission(requestId))

        val confirmation = words.copy(tags = words.tags + MessageTagFfi(listOf("settles", requestId)))
        progress.reconcile(sequenceOf(confirmation.copy(deleted = true)))
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(turn.messageIdHex))
        progress.reconcile(sequenceOf(confirmation))
        assertEquals(AgentRequestStatus.Idle, progress.status(turn.messageIdHex))
    }

    /** An old answer recovered from native history must not disable the control after a restart. */
    @Test
    fun reopeningDoesNotRestartAnExpiredWait() {
        val (target, request) = approvalRequest(recordedAt = 1uL)
        val progress = AgentRequestProgress { 0L }
        progress.reconcileHistory(AgentNativeRequestHistory(listOf(request)), listOf(target), progress.historyRevision)
        assertEquals(AgentRequestStatus.Idle, progress.status(target.rowId))
        assertTrue(progress.noResponse(target.rowId))
        assertNull(progress.nextDeadline)
        assertFalse(progress.hasPendingDeliveries)
        assertTrue(progress.hasAdmittedRequests)
        val history = AgentNativeRequestHistory(listOf(request))
        assertNull(history.reusableRequest(target, emptySet()))
        progress.confirm(target.agent, sequenceOf(request.messageIdHex))
        assertFalse(progress.noResponse(target.rowId))
    }

    /** A thread may load its running task from retained history, outside the visible activity page. */
    @Test
    fun reopeningRestoresSubagentStopOnTheRowAndTheRetainedThreadParent() {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6).mapNotNull { it.projected }
        val base = rows.single { it.agentItem?.itemType == "approval" }
        val task =
            requireNotNull(base.agentItem).copy(
                itemType = "task",
                state = AgentItemStateFfi.RUNNING,
                fieldsJson = """{"type":"task","body":{"kind":"subagent"}}""",
            )
        val row = base.copy(agentItem = task)
        val parent = requireNotNull(AgentItemReader.read(TimelineProjector.toAppMessageRecord(row), row))
        val (target, answer) = approvalRequest(recordedAt = (System.currentTimeMillis() / 1000L).toULong())
        val interrupt = MessageTagFfi(listOf("details", """{"action":"interrupt"}"""))
        val stop = answer.copy(tags = answer.tags.filterNot { it.values.first() == "details" } + interrupt)
        val visible = agentRequestTargets(listOf(row))
        val retained = agentRequestTargets(emptyList(), parent)
        assertEquals(listOf(target), visible)
        assertEquals(visible, retained)
        assertEquals(visible, agentRequestTargets(listOf(row), parent))
        val ordinary = row.copy(agentItem = task.copy(fieldsJson = """{"type":"task","body":{"kind":"build"}}"""))
        assertTrue(agentRequestTargets(listOf(ordinary, row.copy(deleted = true))).isEmpty())
        val progress = AgentRequestProgress { 0L }
        progress.reconcileHistory(AgentNativeRequestHistory(listOf(stop)), visible, progress.historyRevision)
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(target.rowId))
        assertFalse(progress.noResponse(target.rowId))
        val restored = AgentRequestProgress { 0L }
        val expired = AgentNativeRequestHistory(listOf(stop.copy(recordedAt = 1uL)))
        restored.reconcileHistory(expired, retained, restored.historyRevision)
        assertEquals(AgentRequestStatus.Idle, restored.status(target.rowId))
        assertTrue(restored.noResponse(target.rowId))
        restored.confirm(target.agent, sequenceOf(stop.messageIdHex))
        assertFalse(restored.noResponse(target.rowId))
    }

    /** The wait ends once. A forged receipt cannot clear the notice, and a late genuine one can. */
    @Test
    fun onlyTheIntendedAgentClearsAnUnansweredRequest() {
        var now = 0L
        val progress = AgentRequestProgress { now }
        progress.begin("question", "agent")
        progress.completeAdmission("question", AgentRequestAdmission("first"))
        now = AGENT_REPLY_TIMEOUT_MILLIS - 1
        progress.expireRequests()
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status("question"))
        assertFalse(progress.noResponse("question"))
        progress.begin("another", "agent")
        progress.completeAdmission("another", AgentRequestAdmission("second"))
        now++
        progress.expireRequests()
        assertEquals(AgentRequestStatus.Idle, progress.status("question"))
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status("another"))
        progress.confirm("other", sequenceOf("first"))
        assertTrue(progress.noResponse("question"))
        progress.confirm("agent", sequenceOf("first"))
        assertFalse(progress.noResponse("question"))
        assertEquals(now + AGENT_REPLY_TIMEOUT_MILLIS - 1, progress.nextDeadline)
    }

    /** On resume, a deadline passed in deep sleep is over even if the scheduled delay has not fired. */
    @Test
    fun resumingAfterSleepReleasesOnlyElapsedAdmissions() {
        var now = 0L
        val progress = AgentRequestProgress { now }
        progress.begin("turn", "agent")
        progress.completeAdmission("turn", AgentRequestAdmission("stop"))
        val deadline = requireNotNull(progress.nextDeadline)
        now = AGENT_REPLY_TIMEOUT_MILLIS - 5_000L
        assertEquals(5_000L, progress.waitMillis(deadline))
        now += 10 * AGENT_REPLY_TIMEOUT_MILLIS
        progress.expireRequests()
        assertEquals(0L, progress.waitMillis(deadline))
        assertTrue(progress.noResponse("turn"))
        progress.begin("turn", "agent")
        progress.completeAdmission("turn", AgentRequestAdmission("retry"))
        progress.expireRequests()
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status("turn"))
    }

    /** Elapsed time can expire the wait even when the wall clock still makes the old event look recent. */
    @Test
    fun failedRetryKeepsTheExpiredEventOutOfAdmission() {
        val (target, request) = approvalRequest(recordedAt = (System.currentTimeMillis() / 1000L).toULong())
        val history = AgentNativeRequestHistory(listOf(request))
        val row = target.rowId
        var now = 0L
        val progress = AgentRequestProgress { now }
        progress.reconcileHistory(history, listOf(target), progress.historyRevision)
        now = AGENT_REPLY_TIMEOUT_MILLIS
        progress.expireRequests()
        assertEquals(request.messageIdHex, history.reusableRequest(target, emptySet())?.eventId)
        repeat(2) {
            progress.begin(row, target.agent)
            assertEquals(AgentRequestStatus.Sending, progress.status(row))
            assertNull(history.reusableRequest(target, progress.excludedAdmissionIds(row)))
            progress.completeAdmission(row, null)
            assertTrue(progress.noResponse(row))
            progress.reconcileHistory(history, listOf(target), progress.historyRevision)
            assertEquals(AgentRequestStatus.Idle, progress.status(row))
            assertNull(progress.nextDeadline)
        }
        progress.begin(row, target.agent)
        progress.completeAdmission(row, AgentRequestAdmission("replacement"))
        progress.confirm(target.agent, sequenceOf(request.messageIdHex))
        assertEquals(setOf("replacement"), progress.admittedEventIds)
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(row))
    }

    /** A late receipt during a retry retires only its fallback, even if the new tap then fails. */
    @Test
    fun failedRetryDoesNotResurrectAnAlreadyConfirmedRequest() {
        val progress = AgentRequestProgress { 0L }
        progress.begin("turn", "agent")
        progress.completeAdmission("turn", AgentRequestAdmission("first", recordedAt = 1uL))
        progress.begin("turn", "agent")
        assertTrue(progress.hasAdmittedRequests)
        assertFalse(progress.hasPendingDeliveries)
        progress.confirm("agent", sequenceOf("first"))
        assertEquals(AgentRequestStatus.Sending, progress.status("turn"))
        progress.completeAdmission("turn", null)
        assertEquals(AgentRequestStatus.Idle, progress.status("turn"))
        assertFalse(progress.noResponse("turn"))
        assertTrue(progress.excludedAdmissionIds("turn").isEmpty())
        assertFalse(progress.hasAdmittedRequests)
    }

    /** A retry can be rejected after admission with an earlier wall-clock timestamp than its predecessor. */
    @Test
    fun rejectedReplacementDoesNotReviveTheOlderRequest() {
        val (target, request) = approvalRequest(recordedAt = (System.currentTimeMillis() / 1000L).toULong())
        val row = target.rowId
        val rejected = request.copy(messageIdHex = "second", recordedAt = request.recordedAt - 1uL, invalidated = true)
        val history = AgentNativeRequestHistory(listOf(request, rejected))
        var now = 0L
        val progress = AgentRequestProgress { now }
        progress.begin(row, target.agent)
        progress.completeAdmission(row, AgentRequestAdmission(request.messageIdHex))
        now = AGENT_REPLY_TIMEOUT_MILLIS
        progress.expireRequests()
        progress.begin(row, target.agent)
        progress.completeAdmission(row, AgentRequestAdmission(rejected.messageIdHex))
        assertTrue(progress.reconcileHistory(history, listOf(target), progress.historyRevision))
        assertEquals(AgentRequestStatus.Idle, progress.status(row))
        assertNull(history.reusableRequest(target, progress.excludedAdmissionIds(row)))
        progress.clear()
        assertTrue(progress.excludedAdmissionIds(row).isEmpty())
    }

    /** A failed send must reread native history even if its fallback has the same id as before the tap. */
    @Test
    fun failedRetryRefreshesTheOriginalDeliveryStatus() {
        val (target, request) = approvalRequest(recordedAt = 1uL)
        val progress = AgentRequestProgress { 0L }
        val targets = listOf(target)
        progress.reconcileHistory(AgentNativeRequestHistory(listOf(request)), targets, progress.historyRevision)
        val before = progress.historyRevision
        progress.begin(target.rowId, target.agent)
        progress.completeAdmission(target.rowId, null)
        assertTrue(progress.historyRevision > before)
        val history = AgentNativeRequestHistory(listOf(request.copy(invalidated = true)))
        assertTrue(progress.reconcileHistory(history, targets, progress.historyRevision))
        assertFalse(progress.noResponse(target.rowId))
    }

    /** One early wake must still release Stop without waiting for a resume or any other state change. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun earlyWakeSchedulesTheRemainingMillisecond() =
        runTest {
            val progress = AgentRequestProgress { (testScheduler.currentTime - 1L).coerceAtLeast(0L) }
            progress.begin("turn", "agent")
            progress.completeAdmission("turn", AgentRequestAdmission("stop"))
            progress.awaitRequestTimeout(requireNotNull(progress.nextDeadline))
            assertEquals(AGENT_REPLY_TIMEOUT_MILLIS + 1L, testScheduler.currentTime)
            assertEquals(AgentRequestStatus.Idle, progress.status("turn"))
            assertTrue(progress.noResponse("turn"))
        }

    /** Count the time already spent waiting and tolerate subsecond precision and clock skew. */
    @Test
    fun restoredWaitKeepsOnlyItsRemainingTime() {
        val sent = AgentRequestAdmission("request", recordedAt = 100uL)
        assertEquals(14_500L, sent.remainingMillis(130_500L))
        assertEquals(0L, sent.remainingMillis(145_000L))
        assertEquals(AGENT_REPLY_TIMEOUT_MILLIS, sent.remainingMillis(99_000L))
        val invalid = sent.copy(recordedAt = ULong.MAX_VALUE)
        assertEquals(AGENT_REPLY_TIMEOUT_MILLIS, invalid.remainingMillis(130_500L))
    }

    /** A reopened chat shows a sent answer as awaiting until the agent itself settles it. */
    @Test
    fun reopeningRestoresDurableAnswerUntilAnAuthenticatedRawEditSettlesIt() {
        val (target, request) = approvalRequest(recordedAt = (System.currentTimeMillis() / 1000L).toULong())
        val settlement =
            request.copy(
                sender = target.agent,
                direction = "received",
                messageIdHex = "a2".repeat(32),
                kind = 1009uL,
                tags = listOf(MessageTagFfi(listOf("settles", request.messageIdHex))),
            )
        val progress = AgentRequestProgress { 0L }
        progress.reconcileHistory(
            AgentNativeRequestHistory(listOf(request, settlement.copy(sender = "a3".repeat(32)))),
            listOf(target),
            progress.historyRevision,
        )
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(target.rowId))
        val history = AgentNativeRequestHistory(listOf(request))
        assertEquals(request.messageIdHex, history.reusableRequest(target, emptySet())?.eventId)
        assertNull(history.reusableRequest(target, setOf(request.messageIdHex)))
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

    /** A native approval and the viewer’s answer, with a controllable send time. */
    private fun approvalRequest(recordedAt: ULong): Pair<AgentRequestTarget, AppMessageRecordFfi> {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        val approval = rows.single { it.projected?.agentItem?.itemType == "approval" }.record
        val target = AgentRequestTarget(approval.messageIdHex, approval.sender)
        val request =
            approval.copy(
                messageIdHex = "a1".repeat(32),
                recordedAt = recordedAt,
                direction = "sent",
                kind = 1202uL,
                tags =
                    listOf(
                        MessageTagFfi(listOf("p", approval.sender)),
                        MessageTagFfi(listOf("e", approval.messageIdHex)),
                        MessageTagFfi(listOf("details", """{"action":"choice","choice":"c0"}""")),
                    ),
            )
        return target to request
    }
}
