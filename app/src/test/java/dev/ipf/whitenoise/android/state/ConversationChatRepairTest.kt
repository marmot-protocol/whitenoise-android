package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.GroupRejoinInvitationFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** One tap asks MDK once for a repair, and only the chat that asked shows the answer. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationChatRepairTest {
    private val requests = mutableListOf<List<Any?>>()
    private val offerAnswers = mutableListOf<Pair<String, List<Any?>>>()
    private var waiting: Continuation<Any?>? = null
    private var stored: SiblingChatRecoveryStatusFfi? = null
    private var readStatus: suspend () -> SiblingChatRecoveryStatusFfi? = { stored }
    private var reads = 0
    private var invitations = emptyList<GroupRejoinInvitationFfi>()
    private val app = testAppState()

    /** A second tap while MDK has not answered sends nothing, and the answer shows without a further read. */
    @Test
    fun oneTapSendsOneRequestAndShowsItsAnswer() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            launch { controller.groupRecovery.requestChatRepair() }
            launch { controller.groupRecovery.requestChatRepair() }
            assertEquals(listOf(listOf<Any?>(ACCOUNT_REF, GROUP_ID)), requests)
            assertTrue(controller.groupRecoveryMutationInFlight)
            assertEquals(R.string.chat_repair_looking, controller.groupRecovery.chatRepairNotice?.message)

            answer(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertFalse(controller.groupRecoveryMutationInFlight)
            assertEquals(R.string.chat_repair_running, controller.groupRecovery.chatRepairNotice?.message)
            assertEquals(1, requests.size)
        }

    /** Each decision sends the corresponding command once and displays the returned phase. */
    @Test
    fun aCurrentOfferCanBeContinuedOrStopped() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            val cases =
                listOf(
                    Triple(true, "confirmSiblingChatResync", SiblingChatRecoveryStateFfi.GRANTED),
                    Triple(false, "cancelSiblingChatResync", SiblingChatRecoveryStateFfi.CANCELLED),
                )
            for ((confirm, method, result) in cases) {
                offerAnswers.clear()
                stored = offer
                val recovery = controller().groupRecovery
                recovery.refreshGroupRecoveryStatus()
                assertEquals(offer, recovery.groupRecoveryStatus.pendingSiblingRepairOffer)
                assertNull(recovery.chatRepairNotice)
                repeat(2) { launch { recovery.answerChatRepairOffer(offer, confirm) } }
                assertEquals(listOf(method to listOf<Any?>(ACCOUNT_REF, GROUP_ID)), offerAnswers)
                answer(siblingRepair(result))
                assertEquals(result, recovery.groupRecoveryStatus?.siblingRecovery?.state)
                assertFalse(recovery.groupRecoveryMutationInFlight)
            }
        }

    /** A replaced offer and a later restore each require their own review. */
    @Test
    fun aChangedOfferIsRefreshedWithoutSendingTheOldDecision() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            val statuses =
                listOf(
                    offer.copy(startedAt = 3uL, updatedAt = 4uL),
                    siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION),
                )
            for (current in statuses) {
                stored = offer
                val recovery = controller().groupRecovery
                recovery.refreshGroupRecoveryStatus()
                stored = current
                recovery.answerChatRepairOffer(offer, confirm = true)
                assertTrue(offerAnswers.isEmpty())
                assertEquals(current, recovery.groupRecoveryStatus?.siblingRecovery)
                assertFalse(recovery.groupRecoveryMutationInFlight)
            }
        }

    /** A closed worker prevents either answer and leaves a safe retry for its status. */
    @Test
    fun aPendingOfferCanBeCheckedAgainAfterTheWorkerCloses() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            stored = offer
            for (confirm in listOf(true, false)) {
                readStatus = { stored }
                val recovery = controller().groupRecovery
                recovery.refreshGroupRecoveryStatus()
                readStatus = { throw MarmotKitException.TransportClosed() }

                recovery.answerChatRepairOffer(offer, confirm)

                assertTrue(recovery.groupRecoveryReadFailed)
                assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)
                assertTrue(offerAnswers.isEmpty())
                assertFalse(recovery.groupRecoveryMutationInFlight)

                readStatus = { stored }
                if (confirm) recovery.retryGroupRecoveryStatus() else recovery.recheckChatRepair()
                assertFalse(recovery.groupRecoveryReadFailed)
                assertNull(recovery.chatRepairNotice)
                assertEquals(offer, recovery.groupRecoveryStatus.pendingSiblingRepairOffer)
                assertTrue(offerAnswers.isEmpty())
            }
        }

    /** A group update during a refused reply still refreshes and shows the originating offer's error. */
    @Test
    fun aFailedDecisionRefreshesAndReportsAfterAGroupUpdate() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            for (confirm in listOf(true, false)) {
                stored = offer
                val controller = controller()
                val recovery = controller.groupRecovery
                recovery.refreshGroupRecoveryStatus()
                launch { recovery.answerChatRepairOffer(offer, confirm) }

                recovery.advanceLifetime()
                val refreshed = offer.copy(updatedAt = 9uL)
                stored = refreshed
                refuse("repair_offer_refused")

                assertEquals(refreshed, recovery.groupRecoveryStatus.pendingSiblingRepairOffer)
                assertEquals(R.string.chat_repair_offer_failed, recovery.chatRepairNotice?.message)
                assertNull(controller.lastMutationError)
                assertFalse(recovery.groupRecoveryMutationInFlight)
            }
        }

    /** An in-flight refusal cannot appear in the replacement runtime after an account switch. */
    @Test
    fun aFailedDecisionDoesNotPublishToAReplacementRuntime() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            stored = offer
            val controller = controller()
            val recovery = controller.groupRecovery
            recovery.refreshGroupRecoveryStatus()
            launch { recovery.answerChatRepairOffer(offer, confirm = true) }

            replaceConversationTestRuntimeOwner(app)
            refuse("repair_offer_refused")

            assertEquals(2, reads)
            assertNull(recovery.chatRepairNotice)
            assertNull(controller.lastMutationError)
            assertFalse(recovery.groupRecoveryMutationInFlight)
        }

    /** Replacing the runtime while the fresh read runs withdraws the decision. */
    @Test
    fun aDecisionWaitingForStatusCannotReachAReplacementRuntime() =
        runTest(UnconfinedTestDispatcher()) {
            val offer = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_GRANT_CONFIRMATION)
            stored = offer
            val recovery = controller().groupRecovery
            recovery.refreshGroupRecoveryStatus()
            val read = holdNextRead()
            launch { recovery.answerChatRepairOffer(offer, confirm = false) }
            assertTrue(recovery.groupRecoveryMutationInFlight)
            replaceConversationTestRuntimeOwner(app)
            read.complete(offer)
            assertTrue(offerAnswers.isEmpty())
            assertFalse(recovery.groupRecoveryMutationInFlight)
        }

    /** A status read that is still running when the user taps is published first, so it never replaces the answer. */
    @Test
    fun aSlowReadFromBeforeTheRequestCannotReplaceItsAnswer() =
        runTest(UnconfinedTestDispatcher()) {
            val slowRead = holdNextRead()
            val controller = controller()
            launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
            launch { controller.groupRecovery.requestChatRepair() }
            assertEquals("the request waits for the read", 0, requests.size)
            assertEquals(R.string.chat_repair_looking, controller.groupRecovery.chatRepairNotice?.message)

            slowRead.complete(siblingRepair(SiblingChatRecoveryStateFfi.HEALED))
            assertEquals(chatRepairRequestedNotice, controller.groupRecovery.chatRepairNotice)
            answer(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertEquals(R.string.chat_repair_running, controller.groupRecovery.chatRepairNotice?.message)
            assertEquals("the answer needs no further read", 1, reads)
        }

    /** Any number of events during a request cost one read after its answer, and one during a read costs another. */
    @Test
    fun eventsThatWaitTogetherShareOneRead() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            launch { controller.groupRecovery.requestChatRepair() }
            repeat(3) { launch { controller.groupRecovery.refreshGroupRecoveryStatus() } }
            assertEquals(0, reads)
            val firstRead = holdNextRead()
            answer(siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
            assertEquals(1, reads)

            repeat(2) { launch { controller.groupRecovery.refreshGroupRecoveryStatus() } }
            stored = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION)
            firstRead.complete(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertEquals("the events during the first read may be newer than it", 2, reads)
            assertEquals(
                R.string.chat_repair_needs_confirmation,
                controller.groupRecovery.chatRepairNotice?.message,
            )
        }

    /** When neither the request nor the read after it succeeds, the refusal shows and not the earlier success. */
    @Test
    fun aFailedRequestWithAFailedReadShowsTheRefusal() =
        runTest(UnconfinedTestDispatcher()) {
            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
            val controller = controller()
            controller.groupRecovery.refreshGroupRecoveryStatus()
            launch { controller.groupRecovery.requestChatRepair() }
            readStatus = { error("MDK cannot answer") }
            refuse("not_trusted_device_group")
            assertEquals("one read before and one after", 2, reads)
            assertEquals(R.string.chat_repair_refused_not_linked, controller.groupRecovery.chatRepairNotice?.message)
        }

    /** Nothing was known before the refusal, so a success read afterwards may be old and does not replace it. */
    @Test
    fun aRefusalOutlivesAnOldSuccessThatWasNeverRead() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            readStatus = { error("MDK cannot answer") }
            controller.groupRecovery.refreshGroupRecoveryStatus()
            launch { controller.groupRecovery.requestChatRepair() }
            refuse("not_trusted_device_group")

            readStatus = { stored }
            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
            controller.groupRecovery.refreshGroupRecoveryStatus()
            assertEquals(R.string.chat_repair_refused_not_linked, controller.groupRecovery.chatRepairNotice?.message)

            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED, updatedAt = 9uL)
            controller.groupRecovery.refreshGroupRecoveryStatus()
            assertEquals(R.string.chat_repair_done, controller.groupRecovery.chatRepairNotice?.message)
        }

    /** When MDK turns out to be repairing by itself, a request that waited for that status is not sent. */
    @Test
    fun aRepairThatStartedMeanwhileMakesTheRequestUnnecessary() =
        runTest(UnconfinedTestDispatcher()) {
            val slowRead = holdNextRead()
            val controller = controller()
            launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
            launch { controller.groupRecovery.requestChatRepair() }
            slowRead.complete(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertEquals(0, requests.size)
            assertFalse(controller.groupRecoveryMutationInFlight)
            assertEquals(R.string.chat_repair_running, controller.groupRecovery.chatRepairNotice?.message)
        }

    /**
     * A group update makes the answer stale and the read after it fails. The result is then unknown: the earlier
     * success stays hidden, and Retry reads the status once per tap without asking for another repair.
     */
    @Test
    fun aStaleAnswerWithAFailedReadOffersOnlyAnotherCheck() =
        runTest(UnconfinedTestDispatcher()) {
            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
            val controller = controller()
            val recovery = controller.groupRecovery
            recovery.refreshGroupRecoveryStatus()
            launch { recovery.requestChatRepair() }
            recovery.advanceLifetime()
            readStatus = { error("MDK cannot answer") }
            answer(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)
            recovery.recheckChatRepair()
            assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)
            assertEquals(3, reads)

            val retried = holdNextRead()
            repeat(2) { launch { recovery.recheckChatRepair() } }
            assertEquals(chatRepairUncheckedNotice(checking = true), recovery.chatRepairNotice)
            retried.complete(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
            assertEquals(R.string.chat_repair_running, recovery.chatRepairNotice?.message)
            assertEquals("the second tap read nothing", 4, reads)
            recovery.recheckChatRepair()
            assertEquals("a known status needs no check", 4, reads)
            assertEquals("no check asked for a repair", 1, requests.size)
        }

    /** Progress that can no longer be read is not shown as progress: Retry reads what became of it. */
    @Test
    fun progressThatCannotBeReadOffersACheck() =
        runTest(UnconfinedTestDispatcher()) {
            val recovery = controller().groupRecovery
            launch { recovery.requestChatRepair() }
            answer(siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
            assertEquals(R.string.chat_repair_looking, recovery.chatRepairNotice?.message)

            readStatus = { error("MDK cannot answer") }
            recovery.refreshGroupRecoveryStatus()
            assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)
            readStatus = { siblingRepair(SiblingChatRecoveryStateFfi.HEALED) }
            recovery.recheckChatRepair()
            assertEquals(R.string.chat_repair_done, recovery.chatRepairNotice?.message)

            readStatus = { error("MDK cannot answer") }
            recovery.refreshGroupRecoveryStatus()
            assertEquals("a finished repair stays shown", R.string.chat_repair_done, recovery.chatRepairNotice?.message)
            assertEquals(1, requests.size)
        }

    /** Once the last invitation is declined and the read after it fails, only a check is left, never a repair. */
    @Test
    fun aDeclinedReviewThatCannotBeReadOffersACheck() =
        runTest(UnconfinedTestDispatcher()) {
            val invitation = GroupRejoinInvitationFfi("welcome", "own", epoch = 1uL, localStateToken = "token")
            invitations = listOf(invitation)
            stored = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION)
            val recovery = controller().groupRecovery
            recovery.refreshGroupRecoveryStatus()
            readStatus = { error("MDK cannot answer") }
            recovery.confirmGroupRejoin(invitation)
            assertEquals(
                "an offer whose confirmation failed can still be reviewed",
                R.string.chat_repair_needs_confirmation,
                recovery.chatRepairNotice?.message,
            )

            recovery.declineGroupRejoin(invitation)
            assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)

            invitations = emptyList()
            readStatus = { siblingRepair(SiblingChatRecoveryStateFfi.FAILED) }
            recovery.recheckChatRepair()
            assertEquals(R.string.chat_repair_failed, recovery.chatRepairNotice?.message)
            assertEquals("Retry asked for no repair", 0, requests.size)
        }

    /** A read that fails after an overlapping one succeeded still leaves the progress unknown. */
    @Test
    fun aLaterFailedReadIsNotHiddenByAnEarlierSuccess() =
        runTest(UnconfinedTestDispatcher()) {
            val recovery = controller().groupRecovery
            val firstRead = holdNextRead()
            repeat(2) { launch { recovery.refreshGroupRecoveryStatus() } }
            readStatus = { error("MDK cannot answer") }
            firstRead.complete(siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
            assertEquals(2, reads)
            assertEquals(chatRepairUncheckedNotice(checking = false), recovery.chatRepairNotice)
        }

    /** A chat the user leaves while the confirmed request waits for a read is not asked about any more. */
    @Test
    fun aChatThatIsNoLongerOfferedTheRepairSendsNothing() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            var offered = true
            val slowRead = holdNextRead()
            launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
            launch { controller.groupRecovery.requestChatRepair { offered } }
            offered = false
            slowRead.complete(null)
            assertEquals(0, requests.size)
            assertFalse(controller.groupRecoveryMutationInFlight)
            assertNull(controller.groupRecovery.chatRepairNotice)
        }

    /** Not every group update reads the status, so a stale answer is always followed by one read, shared if it can. */
    @Test
    fun aStaleAnswerIsFollowedByOneRead() =
        runTest(UnconfinedTestDispatcher()) {
            for (updateReadsToo in listOf(false, true)) {
                reads = 0
                stored = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED)
                val recovery = controller().groupRecovery
                launch { recovery.requestChatRepair() }
                recovery.advanceLifetime()
                if (updateReadsToo) launch { recovery.refreshGroupRecoveryStatus() }
                val read = holdNextRead()
                answer(siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
                assertEquals(chatRepairRequestedNotice, recovery.chatRepairNotice)
                read.complete(stored)
                assertEquals(R.string.chat_repair_running, recovery.chatRepairNotice?.message)
                assertEquals(1, reads)
            }
        }

    /** A cancelled call, whether it was waiting or already asking MDK, lets the next one through. */
    @Test
    fun cancellingACallReleasesTheLock() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            holdNextRead()
            val runningRead = launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
            val waitingRequest = launch { controller.groupRecovery.requestChatRepair() }
            waitingRequest.cancel()
            assertFalse(controller.groupRecoveryMutationInFlight)
            assertNull("nothing was asked", controller.groupRecovery.chatRepairNotice)
            runningRead.cancel()

            val runningRequest = launch { controller.groupRecovery.requestChatRepair() }
            assertEquals(1, requests.size)
            runningRequest.cancel()
            // The native binding resumes a cancelled call this way.
            takeWaiting().resumeWithException(CancellationException("cancelled"))
            stored = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED)
            controller.groupRecovery.refreshGroupRecoveryStatus()
            assertFalse(controller.groupRecoveryMutationInFlight)
            assertEquals(R.string.chat_repair_running, controller.groupRecovery.chatRepairNotice?.message)
        }

    /** The refusal replaces an old result, and the next status MDK reports replaces the refusal. */
    @Test
    fun aRefusalShowsUntilMdkReportsSomethingNewer() =
        runTest(UnconfinedTestDispatcher()) {
            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
            val controller = controller()
            controller.retryGroupRecoveryStatus()
            assertEquals(R.string.chat_repair_done, controller.groupRecovery.chatRepairNotice?.message)

            launch { controller.groupRecovery.requestChatRepair() }
            refuse("not_trusted_device_group")
            assertEquals(R.string.chat_repair_refused_not_linked, controller.groupRecovery.chatRepairNotice?.message)
            controller.retryGroupRecoveryStatus()
            assertEquals(
                "the same status is no news",
                R.string.chat_repair_refused_not_linked,
                controller.groupRecovery.chatRepairNotice?.message,
            )

            stored = siblingRepair(SiblingChatRecoveryStateFfi.GRANTED, updatedAt = 9uL)
            controller.retryGroupRecoveryStatus()
            assertEquals(R.string.chat_repair_running, controller.groupRecovery.chatRepairNotice?.message)
        }

    /** An answer that arrives after the chat closed or the runtime changed is dropped, a refusal included. */
    @Test
    fun aLateAnswerIsDropped() =
        runTest(UnconfinedTestDispatcher()) {
            val leave =
                listOf<(ConversationController) -> Unit>(
                    { it.onCleared() },
                    { replaceConversationTestRuntimeOwner(app) },
                )
            val answers =
                listOf<() -> Unit>(
                    { answer(siblingRepair(SiblingChatRecoveryStateFfi.HEALED)) },
                    { refuse("not_trusted_device_group") },
                )
            for (left in leave) {
                for (reply in answers) {
                    val controller = controller()
                    launch { controller.groupRecovery.requestChatRepair() }
                    left(controller)
                    reply()
                    assertNull(controller.groupRecoveryStatus)
                    assertEquals("a replaced runtime is not read either", 0, reads)
                    assertEquals(chatRepairUncheckedNotice(checking = false), controller.groupRecovery.chatRepairNotice)
                    assertFalse(controller.groupRecoveryMutationInFlight)
                }
            }
            assertEquals(leave.size * answers.size, requests.size)
        }

    /** Another chat's status is never shown here, even as the answer to this chat's own request. */
    @Test
    fun anAnswerForAnotherChatIsDropped() =
        runTest(UnconfinedTestDispatcher()) {
            val controller = controller()
            launch { controller.groupRecovery.requestChatRepair() }
            resume(recovery(siblingRepair(SiblingChatRecoveryStateFfi.HEALED)).copy(groupIdHex = "cc".repeat(32)))
            assertNull(controller.groupRecoveryStatus?.siblingRecovery)
            assertNull("this chat's own status was read instead", controller.groupRecovery.chatRepairNotice)
        }

    /**
     * MDK reports a repair's progress only as a runtime group event, because the group record stays as it was. The
     * event for this chat re-reads the status, one for another chat does not, and opening the stream reads what
     * passed while there was none.
     */
    @Test
    fun aGroupEventShowsTheRepairsProgress() =
        runTest(UnconfinedTestDispatcher()) {
            // Counts the status reads of an event loop that meets one event for [groupIdHex], or none when it is null.
            fun readsAfter(groupIdHex: String?): Int {
                stored = null
                reads = 0
                val controller = controller { oneEvent(groupIdHex) }
                val loop =
                    launch {
                        controller.groupRecovery.runGroupConvergenceEventLoop(
                            ACCOUNT_REF,
                            awaitOpen = {},
                            retryMillis = 1L,
                        )
                    }
                testScheduler.runCurrent()
                loop.cancel()
                if (reads == 2) {
                    assertEquals(R.string.chat_repair_done, controller.groupRecovery.chatRepairNotice?.message)
                }
                return reads
            }
            assertEquals("only the opened stream reads", 1, readsAfter(groupIdHex = null))
            assertEquals("another chat's event reads nothing", 1, readsAfter("cc".repeat(32)))
            assertEquals("this chat's event reads again", 2, readsAfter(GROUP_ID))
        }

    /** A repair request that is still running does not hold up the events of this chat. */
    @Test
    fun aRunningRequestDoesNotBlockTheEventLoop() =
        runTest(UnconfinedTestDispatcher()) {
            var received = 0
            val events =
                object : RuntimeEventStream {
                    override suspend fun next(): MarmotEventFfi {
                        if (received == 3) awaitCancellation()
                        received++
                        return MarmotEventFfi.GroupStateUpdated("aa".repeat(32), ACCOUNT_REF, GROUP_ID)
                    }

                    override fun destroy() = Unit
                }
            val controller = controller { events }
            launch { controller.groupRecovery.requestChatRepair() }
            val loop = launch { controller.groupRecovery.runGroupConvergenceEventLoop(ACCOUNT_REF, awaitOpen = {}) }
            assertEquals(3, received)
            answer(siblingRepair(SiblingChatRecoveryStateFfi.PROBING))
            assertEquals("all of them share one read", 1, reads)
            loop.cancel()
        }

    /** The next status read waits for the returned answer, and those after it read [stored]. */
    private fun holdNextRead(): CompletableDeferred<SiblingChatRecoveryStatusFfi?> {
        val held = CompletableDeferred<SiblingChatRecoveryStatusFfi?>()
        readStatus = {
            readStatus = { stored }
            held.await()
        }
        return held
    }

    /** Finishes the repair and then reports [groupIdHex] once, or, when it is null, reports nothing at all. */
    private fun oneEvent(groupIdHex: String?) =
        object : RuntimeEventStream {
            private var sent = false

            override suspend fun next(): MarmotEventFfi {
                if (sent || groupIdHex == null) awaitCancellation()
                sent = true
                stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
                return MarmotEventFfi.GroupStateUpdated("aa".repeat(32), ACCOUNT_REF, groupIdHex)
            }

            override fun destroy() = Unit
        }

    /** Lets the waiting repair request return a status with [repair]. */
    private fun answer(repair: SiblingChatRecoveryStatusFfi) = resume(recovery(repair))

    /** Lets the waiting repair request return [status]. */
    private fun resume(status: GroupRecoveryStatusFfi) = takeWaiting().resumeWith(Result.success(status))

    /** Lets the waiting repair request fail with the MDK refusal [code]. */
    private fun refuse(code: String) = takeWaiting().resumeWithException(MarmotKitException.Refused(code))

    /** The one request that waits now; a second answer to it fails the test. */
    private fun takeWaiting() = checkNotNull(waiting) { "no repair request is waiting" }.also { waiting = null }

    /** The recovery status of the test's chat with [repair] as its latest repair. */
    private fun recovery(repair: SiblingChatRecoveryStatusFfi?): GroupRecoveryStatusFfi {
        val status = featureRecoveryStatus(groupIdHex = GROUP_ID)
        return status.copy(siblingRecovery = repair, rejoinInvitations = invitations)
    }

    /** A conversation whose stored status is [stored] and whose repair request waits for the test's answer. */
    private fun controller(events: suspend () -> RuntimeEventStream = { error("no event stream in this test") }) =
        ConversationController(
            appState = app,
            initialGroup = conversationTimelineTestGroup(),
            groupRecoveryStatusReader = { _, _ ->
                reads++
                recovery(readStatus())
            },
            groupConvergenceReader = { _, _ -> GroupConvergenceState(false) },
            runtimeEventStreamOpener = events,
            historyNoticesReader = { emptyList() },
        )

    /** An app with one signed-in account over the scripted [runtime]. */
    private fun testAppState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { "aa".repeat(32) },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = "aa".repeat(32))),
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = AppMarmotRuntime("test", runtime()),
            marmotIoDispatcher = Dispatchers.Unconfined,
        )

    /** Records each repair request and leaves it waiting, and accepts that an invitation is declined. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            if (method.name == "declineGroupRejoin") return@newProxyInstance Unit
            when (method.name) {
                "requestSiblingChatResync" -> requests += arguments.dropLast(1)
                "confirmSiblingChatResync", "cancelSiblingChatResync" -> {
                    offerAnswers += method.name to arguments.dropLast(1)
                }
                else -> error("Unexpected native call: ${method.name}")
            }
            @Suppress("UNCHECKED_CAST")
            waiting = arguments.last() as Continuation<Any?>
            COROUTINE_SUSPENDED
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_REF = "alice"
        val GROUP_ID = conversationTimelineTestGroup().groupIdHex
    }
}
