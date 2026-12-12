package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sign-in answers stay distinct, a failed check is not an empty list, and dismissing a warning does nothing else. */
class SignInReviewControllerTest {
    private class Native : SignInReviewNative {
        val calls = mutableListOf<String>()
        var listed: suspend () -> List<UnrecognizedSignInFfi> = { listOf(signIn("a")) }
        var checked: suspend () -> List<UnrecognizedSignInFfi> = { listOf(signIn("a"), signIn("b")) }
        var warning: suspend () -> List<CompromiseWarningItemFfi> = { emptyList() }
        var fresh: suspend () -> Boolean = { false }
        var act: suspend () -> Unit = {}

        private suspend fun recordAct(call: String) {
            calls += call
            act()
        }

        override suspend fun unrecognizedSignIns(accountRef: String) = listed()

        override suspend fun checkSignIns(accountRef: String): List<UnrecognizedSignInFfi> {
            calls += "check:$accountRef"
            return checked()
        }

        override suspend fun answerSignIn(
            accountRef: String,
            slotIdHex: String,
            response: SignInResponseFfi,
        ) = recordAct("answer:$accountRef:$slotIdHex:$response")

        override suspend fun compromiseWarning(accountRef: String) = warning()

        override suspend fun dismissCompromiseWarning(accountRef: String) = recordAct("dismiss-warning:$accountRef")

        override suspend fun startedFresh(accountRef: String) = fresh()

        override suspend fun startFresh(accountRef: String) = recordAct("start-fresh:$accountRef")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aRefreshBegunBeforeACheckDoesNotReplaceTheCheckedList() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val native = Native().apply { listed = { gate.await().let { listOf(signIn("a")) } } }
            val controller = SignInReviewController(ACCOUNT, native)
            val refresh = launch { controller.refresh() }
            runCurrent()
            controller.check()
            gate.complete(Unit)
            refresh.join()
            assertEquals(listOf("a", "b"), controller.list.signIns.map { it.slotIdHex })
        }

    @Test
    fun aRefreshPublishesEverything() =
        runTest {
            val native =
                Native().apply {
                    warning = { listOf(WARNING) }
                    fresh = { true }
                }
            val controller = SignInReviewController(ACCOUNT, native)
            controller.refresh()
            assertEquals(listOf("a"), controller.list.signIns.map { it.slotIdHex })
            assertTrue(controller.list.loaded)
            assertEquals(listOf(WARNING), controller.warning)
            assertTrue(controller.startedFresh)
        }

    @Test
    fun aFailedCheckKeepsTheListAndMarksTheFailure() =
        runTest {
            val native = Native()
            val controller = SignInReviewController(ACCOUNT, native)
            controller.refresh()
            native.checked = { throw MarmotKitException.TransportClosed() }
            controller.check()
            assertEquals(listOf("a"), controller.list.signIns.map { it.slotIdHex })
            assertTrue(controller.list.checkFailed)
            assertFalse(controller.list.checking)
            assertNull(controller.failure)
        }

    @Test
    fun aSuccessfulCheckReplacesTheListAndClearsTheFailure() =
        runTest {
            val native = Native().apply { checked = { throw MarmotKitException.TransportClosed() } }
            val controller = SignInReviewController(ACCOUNT, native)
            controller.check()
            native.checked = { listOf(signIn("a"), signIn("b")) }
            controller.check()
            assertEquals(listOf("a", "b"), controller.list.signIns.map { it.slotIdHex })
            assertFalse(controller.list.checkFailed)
        }

    @Test
    fun aCheckThatFindsNothingIsNotAFailure() =
        runTest {
            val native =
                Native().apply {
                    checked = { emptyList() }
                    listed = { emptyList() }
                }
            val controller = SignInReviewController(ACCOUNT, native)
            controller.check()
            assertEquals(SignInListState(loaded = true), controller.list)
        }

    @Test
    fun eachAnswerReachesMdkAsItself() =
        runTest {
            val native = Native()
            val controller = SignInReviewController(ACCOUNT, native)
            SignInResponseFfi.entries.forEach { controller.answer("slot", it) }
            assertEquals(SignInResponseFfi.entries.map { "answer:$ACCOUNT:slot:$it" }, native.calls)
        }

    @Test
    fun dismissingTheWarningAnswersNothing() =
        runTest {
            val native = Native()
            SignInReviewController(ACCOUNT, native).dismissWarning()
            assertEquals(listOf("dismiss-warning:$ACCOUNT"), native.calls)
        }

    @Test
    fun startingFreshRejectsNothing() =
        runTest {
            val native = Native()
            SignInReviewController(ACCOUNT, native).startFresh()
            assertEquals(listOf("start-fresh:$ACCOUNT"), native.calls)
        }

    @Test
    fun aFailedAnswerIsReportedOnce() =
        runTest {
            val error = MarmotKitException.TransportClosed()
            val controller = SignInReviewController(ACCOUNT, Native().apply { act = { throw error } })
            controller.answer("slot", SignInResponseFfi.REJECT)
            assertEquals(SignInReviewFailure(SignInReviewAction.Answer, error), controller.failure)
            controller.failureShown()
            assertNull(controller.failure)
        }

    @Test
    fun aRetiredControllerSendsAndPublishesNothing() =
        runTest {
            val native = Native()
            val controller = SignInReviewController(ACCOUNT, native)
            controller.retire()
            controller.refresh()
            controller.check()
            controller.answer("slot", SignInResponseFfi.REJECT)
            assertTrue(native.calls.isEmpty())
            assertEquals(SignInListState(), controller.list)
        }

    @Test
    fun onlyThisAccountsEventsReread() =
        runTest {
            var reads = 0
            val native = Native().apply { listed = { emptyList<UnrecognizedSignInFfi>().also { reads++ } } }
            val controller = SignInReviewController(ACCOUNT, native)
            controller.onEvent(MarmotEventFfi.UnrecognizedSignInsChanged("id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.CompromiseWarningChanged("id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.LinkedDevicesChanged("id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.UnrecognizedSignInsChanged("id", "other"))
            controller.onEvent(MarmotEventFfi.DeviceLinkChanged("id", ACCOUNT))
            assertEquals(3, reads)
        }

    @Test
    fun mineSetsAWaitingSignInAsideAndKeepsIt() =
        runTest {
            val native = Native()
            val kept = mutableListOf<String>()
            val controller = SignInReviewController(ACCOUNT, native) { kept += it }
            controller.markMine(signIn("a"))
            assertEquals(listOf("answer:$ACCOUNT:a:NOT_NOW"), native.calls)
            assertEquals(listOf("a"), kept)
            assertNull(controller.failure)
        }

    @Test
    fun mineOnASignInSetAsideSendsNothing() =
        runTest {
            val native = Native()
            val kept = mutableListOf<String>()
            SignInReviewController(ACCOUNT, native) { kept += it }
                .markMine(signIn("a").copy(state = UnrecognizedSignInStateFfi.NOT_NOW))
            assertEquals(emptyList<String>(), native.calls)
            assertEquals(listOf("a"), kept)
        }

    @Test
    fun aRefusedMineKeepsNothing() =
        runTest {
            val native = Native().apply { act = { throw MarmotKitException.TransportClosed() } }
            val kept = mutableListOf<String>()
            val controller = SignInReviewController(ACCOUNT, native) { kept += it }
            controller.markMine(signIn("a"))
            assertEquals(emptyList<String>(), kept)
            assertEquals(SignInReviewAction.Answer, controller.failure?.action)
        }

    private companion object {
        const val ACCOUNT = "account"
        val WARNING = alertWarning("slot")

        fun signIn(slot: String) = alertSignIn(slot).copy(appearedAt = 1u, lastSeenAt = 2u)
    }
}
