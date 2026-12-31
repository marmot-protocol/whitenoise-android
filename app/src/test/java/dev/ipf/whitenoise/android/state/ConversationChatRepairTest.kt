package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SiblingChatRecoveryStateFfi
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.featureRecoveryStatus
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
    private var waiting: Continuation<Any?>? = null
    private var stored: SiblingChatRecoveryStatusFfi? = null
    private var readStatus: suspend () -> SiblingChatRecoveryStatusFfi? = { stored }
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

    /** A new request hides the last repair's success, and its late answer never replaces progress that came first. */
    @Test
    fun aRetryNeverShowsTheOldSuccessOrAnOlderAnswer() =
        runTest(UnconfinedTestDispatcher()) {
            stored = siblingRepair(SiblingChatRecoveryStateFfi.HEALED)
            val controller = controller()
            controller.retryGroupRecoveryStatus()
            launch { controller.groupRecovery.requestChatRepair() }
            assertEquals(R.string.chat_repair_looking, controller.groupRecovery.chatRepairNotice?.message)

            stored = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION, updatedAt = 9uL)
            controller.retryGroupRecoveryStatus()
            answer(siblingRepair(SiblingChatRecoveryStateFfi.PROBING, updatedAt = 8uL))
            assertEquals(
                R.string.chat_repair_needs_confirmation,
                controller.groupRecovery.chatRepairNotice?.message,
            )
        }

    /** A slow status read that overlaps the repair is read again, whichever of them began first. */
    @Test
    fun aSlowReadThatOverlapsTheRepairDoesNotReplaceItsAnswer() =
        runTest(UnconfinedTestDispatcher()) {
            for (readFirst in listOf(true, false)) {
                val slowRead = holdNextRead()
                val controller = controller()
                if (readFirst) launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
                launch { controller.groupRecovery.requestChatRepair() }
                if (!readFirst) launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
                answer(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
                stored = siblingRepair(SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION)
                slowRead.complete(siblingRepair(SiblingChatRecoveryStateFfi.HEALED))
                assertEquals(
                    "read first: $readFirst",
                    R.string.chat_repair_needs_confirmation,
                    controller.groupRecovery.chatRepairNotice?.message,
                )
            }
        }

    /**
     * MDK's answer was overlapped by an earlier status and cannot be read back. An old success is not shown for it, a
     * restore offer that came first stays, and the next successful read shows the real state.
     */
    @Test
    fun anAnswerThatCannotBeReadBackNeverShowsTheOldSuccess() =
        runTest(UnconfinedTestDispatcher()) {
            val shownMeanwhile =
                mapOf(
                    SiblingChatRecoveryStateFfi.HEALED to R.string.chat_repair_looking,
                    SiblingChatRecoveryStateFfi.AWAITING_CONFIRMATION to R.string.chat_repair_needs_confirmation,
                )
            for ((overlapping, shown) in shownMeanwhile) {
                stored = siblingRepair(overlapping)
                readStatus = { stored }
                val controller = controller()
                launch { controller.groupRecovery.requestChatRepair() }
                controller.groupRecovery.refreshGroupRecoveryStatus()
                val before = controller.groupRecoveryStatus
                readStatus = { error("MDK cannot answer") }
                answer(siblingRepair(SiblingChatRecoveryStateFfi.GRANTED))
                assertEquals(shown, controller.groupRecovery.chatRepairNotice?.message)
                assertEquals("confirmed evidence stays", before, controller.groupRecoveryStatus)

                readStatus = { stored }
                controller.groupRecovery.refreshGroupRecoveryStatus()
                assertEquals(
                    siblingRepair(overlapping).repairNotice(),
                    controller.groupRecovery.chatRepairNotice,
                )
            }
        }

    /** A read that fails after a later one succeeded does not claim that the recovery check failed. */
    @Test
    fun aLateFailedReadDoesNotUndoASuccessfulOne() =
        runTest(UnconfinedTestDispatcher()) {
            val slowRead = holdNextRead()
            val controller = controller()
            launch { controller.groupRecovery.refreshGroupRecoveryStatus() }
            controller.groupRecovery.refreshGroupRecoveryStatus()
            slowRead.completeExceptionally(IllegalStateException("too late"))
            assertFalse(controller.groupRecoveryReadFailed)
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
                    assertNull(controller.groupRecovery.chatRepairNotice)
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
            assertNull(controller.groupRecovery.chatRepairNotice)
        }

    /**
     * MDK reports a repair's progress only as a runtime group event, because the group record stays as it was. The
     * event for this chat re-reads the status, one for another chat does not, and opening the stream reads what
     * passed while there was none.
     */
    @Test
    fun aGroupEventShowsTheRepairsProgress() =
        runTest(UnconfinedTestDispatcher()) {
            fun noticeAfter(groupIdHex: String?): Int? {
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
                return controller.groupRecovery.chatRepairNotice?.message
            }
            assertNull(noticeAfter("cc".repeat(32)))
            stored = null
            assertEquals(R.string.chat_repair_done, noticeAfter(GROUP_ID))
            assertEquals("missed before the stream opened", R.string.chat_repair_done, noticeAfter(groupIdHex = null))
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

    private fun answer(repair: SiblingChatRecoveryStatusFfi) = resume(recovery(repair))

    private fun resume(status: GroupRecoveryStatusFfi) = takeWaiting().resumeWith(Result.success(status))

    private fun refuse(code: String) = takeWaiting().resumeWithException(MarmotKitException.Refused(code))

    private fun takeWaiting() = checkNotNull(waiting) { "no repair request is waiting" }.also { waiting = null }

    private fun recovery(repair: SiblingChatRecoveryStatusFfi?) = featureRecoveryStatus(groupIdHex = GROUP_ID).copy(siblingRecovery = repair)

    /** A conversation whose stored status is [stored] and whose repair request waits for the test's answer. */
    private fun controller(events: suspend () -> RuntimeEventStream = { error("no event stream in this test") }) =
        ConversationController(
            appState = app,
            initialGroup = conversationTimelineTestGroup(),
            groupRecoveryStatusReader = { _, _ -> recovery(readStatus()) },
            groupConvergenceReader = { _, _ -> GroupConvergenceState(false) },
            runtimeEventStreamOpener = events,
            historyNoticesReader = { emptyList() },
        )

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

    /** Records each repair request and leaves it waiting. */
    private fun runtime(): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            arguments,
            ->
            check(method.name == "requestSiblingChatResync") { "Unexpected native call: ${method.name}" }
            requests += arguments.dropLast(1)
            @Suppress("UNCHECKED_CAST")
            waiting = arguments.last() as Continuation<Any?>
            COROUTINE_SUSPENDED
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_REF = "alice"
        val GROUP_ID = conversationTimelineTestGroup().groupIdHex
    }
}
