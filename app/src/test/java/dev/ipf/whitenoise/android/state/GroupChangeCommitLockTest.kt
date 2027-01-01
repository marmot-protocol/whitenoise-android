package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableState
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.GroupCatchUpOutcomeFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** #3289: asking about a refused change never holds the commit lock; acknowledgement and retry share one hold. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupChangeCommitLockTest {
    private val catchUpRequests = Collections.synchronizedList(mutableListOf<List<Any?>>())

    /** A brief gap can close without consent. A normal retry must keep all the caller's admission checks. */
    @Test
    fun aBriefGapClosesWithoutAQuestionOrAcknowledgement() =
        runBlocking {
            var caughtUp = false
            val state =
                appState(
                    runtime { name ->
                        check(name == "catchUpGroup" && !caughtUp) { "Unexpected native call: $name" }
                        caughtUp = true
                        GroupCatchUpOutcomeFfi.CAUGHT_UP
                    },
                )
            val result =
                withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                    state.runGroupChange(ACCOUNT, GROUP) {
                        if (!caughtUp) throw MarmotKitException.GroupCatchingUp(GROUP)
                        assertFalse(isAdmittedGroupChange())
                        "renamed"
                    }
                }
            assertEquals("renamed", result)
            assertEquals(listOf(listOf(ACCOUNT, GROUP, null)), catchUpRequests.toList())
            assertNull(state.groupChangeConfirmations.pending)
        }

    /** A missing runtime cannot silently approve a refused change or suppress the user's choice to wait. */
    @Test
    fun missingRuntimeKeepsTheOriginalCaution() =
        runBlocking {
            val state = appState()
            val refusal = MarmotKitException.GroupCatchingUp(GROUP)
            val change =
                async {
                    runCatching { state.runGroupChange(ACCOUNT, GROUP) { throw refusal } }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            val question = checkNotNull(state.groupChangeConfirmations.pending)
            assertEquals(GroupChangeCaution.CatchingUp, question.caution)
            question.answer(proceed = false)
            val failure = change.await()
            assertTrue(failure is GroupChangeDeclinedException && !failure.withdrawn)
            assertSame(refusal, (failure as GroupChangeDeclinedException).refusal)
        }

    /** A returning gap after a normal retry still needs explicit consent, without another wait. */
    @Test
    fun aRepeatedRefusalAsksOnceAfterTheBoundedRetry() =
        runBlocking {
            val calls = Collections.synchronizedList(mutableListOf<String>())
            val refusal = MarmotKitException.GroupCatchingUp(GROUP)
            val state =
                appState(
                    runtime { name ->
                        calls += name
                        when (name) {
                            "catchUpGroup" -> GroupCatchUpOutcomeFfi.NOT_BEHIND
                            "acknowledgeGroupCatchingUp" -> true
                            else -> nothingOwed(name)
                        }
                    },
                )
            val change =
                async(Dispatchers.Default) {
                    runCatching {
                        state.runGroupChange(ACCOUNT, GROUP) {
                            calls += "attempt"
                            throw refusal
                        }
                    }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            val question = checkNotNull(state.groupChangeConfirmations.pending)
            question.answer(proceed = true)
            assertSame(refusal, withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) { change.await() })
            assertEquals(GroupChangeCaution.CatchingUp, question.caution)
            assertEquals(
                listOf("attempt", "catchUpGroup", "attempt", "acknowledgeGroupCatchingUp", "attempt"),
                calls.filterNot { it == "groupCommitDelivery" },
            )
        }

    /** Catch-up is for the original account even if the initial refusal arrives after a switch. */
    @Test
    fun queuedInviteRecoversWhileAnotherAccountIsActive() =
        runBlocking {
            val state =
                appState(
                    runtime { name ->
                        check(name == "catchUpGroup")
                        GroupCatchUpOutcomeFfi.CAUGHT_UP
                    },
                )
            var checks = 0
            var attempts = 0
            withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                state.runGroupChange(
                    ACCOUNT,
                    GROUP,
                    invite = true,
                    stillWanted = QueuedRosterCheck { true },
                    recheckBeforeAcknowledgement = { ++checks == 1 },
                ) {
                    attempts++
                    if (attempts == 1) {
                        switchActiveAccount(state, "bob")
                        throw MarmotKitException.GroupCatchingUp(GROUP)
                    }
                    assertEquals("bob", state.activeAccountRef)
                    assertFalse(isAdmittedGroupChange())
                }
            }
            assertEquals(2, attempts)
            assertEquals(1, checks)
            assertEquals(listOf(listOf(ACCOUNT, GROUP, null)), catchUpRequests.toList())
            assertNull(state.groupChangeConfirmations.pending)
        }

    /** A confirmed change survives an account switch while MDK catches up. */
    @Test
    fun switchingDuringCatchUpRetriesOnceWithoutBlockingSends() = interruptCatchUp(cancel = false)

    /** An unqueued operation remains bound to its original foreground visit. */
    @Test
    fun switchingDuringUnqueuedCatchUpStillWithdraws() = interruptCatchUp(cancel = false, queued = false)

    /** Cancelling a suspended caller cannot leave a retry, a question or a held lock behind. */
    @Test
    fun cancellingDuringCatchUpReleasesTheLockWithoutRetrying() = interruptCatchUp(cancel = true)

    /** Interrupts a held native call while another operation owns the commit lock. */
    private fun interruptCatchUp(
        cancel: Boolean,
        queued: Boolean = true,
    ) =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<Throwable?>()
            val finish = CountDownLatch(1)
            val state =
                appState(
                    runtime { name ->
                        check(name == "catchUpGroup")
                        started.complete(Unit)
                        check(finish.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        GroupCatchUpOutcomeFfi.CAUGHT_UP
                    },
                )
            var attempts = 0
            val change =
                async(Dispatchers.Default) {
                    runCatching {
                        val wanted: () -> Boolean = if (queued) QueuedRosterCheck { true } else ({ true })
                        state.runGroupChange(ACCOUNT, GROUP, stillWanted = wanted) {
                            attempts++
                            if (attempts == 1) throw MarmotKitException.GroupCatchingUp(GROUP)
                        }
                    }.exceptionOrNull().also { observed.complete(it) }
                }
            try {
                withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) { started.await() }
                withTimeout(MILLIS_PER_SECOND) {
                    state.withGroupCommitLock(ACCOUNT, GROUP) {
                        if (cancel) {
                            change.cancel()
                        } else {
                            val switch = state.accountSwitchHandoff.beginRequest("bob")
                            state.accountSwitchHandoff.finishRequest(switch)
                            assertEquals(ACCOUNT, state.activeAccountRef)
                            assertTrue(state.staysInView(ACCOUNT))
                        }
                    }
                }
            } finally {
                finish.countDown()
            }
            withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                change.join()
                assertEquals("free", state.withGroupCommitLock(ACCOUNT, GROUP) { "free" })
            }
            val failure = withTimeout(MILLIS_PER_SECOND) { observed.await() }
            if (cancel) {
                assertTrue(failure is CancellationException && failure !is GroupChangeDeclinedException)
            } else if (!queued) {
                assertTrue(failure is GroupChangeDeclinedException)
            } else {
                assertNull(failure)
            }
            assertEquals(if (cancel || !queued) 1 else 2, attempts)
            assertNull(state.groupChangeConfirmations.pending)
        }

    /** A cancelled native wait and a revoked roster decision both end the operation before another change. */
    @Test
    fun shutdownAndStaleConsentNeverRetryOrPrompt() =
        runBlocking {
            for (outcome in listOf(GroupCatchUpOutcomeFfi.CANCELLED, GroupCatchUpOutcomeFfi.CAUGHT_UP)) {
                val state = appState(runtime { outcome })
                var attempts = 0
                var rechecks = 0
                val failure =
                    runCatching {
                        withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                            state.runGroupChange(ACCOUNT, GROUP, recheckBeforeAcknowledgement = {
                                rechecks++
                                false
                            }) {
                                attempts++
                                throw MarmotKitException.GroupCatchingUp(GROUP)
                            }
                        }
                    }.exceptionOrNull()
                assertTrue(failure is GroupChangeDeclinedException && failure.withdrawn)
                assertEquals(1, attempts)
                assertEquals(if (outcome == GroupCatchUpOutcomeFfi.CANCELLED) 0 else 1, rechecks)
                assertNull(state.groupChangeConfirmations.pending)
            }
        }

    /** A send to the group goes through while the question is open, and the lock is free once the user waits. */
    @Test
    fun anOpenQuestionDoesNotHoldUpSendsToTheGroup() =
        runBlocking {
            val state =
                appState(
                    runtime { name ->
                        if (name == "catchUpGroup") error("fetch failed")
                        nothingOwed(name)
                    },
                )
            val change =
                background.async {
                    runCatching {
                        state.withGroupCommitLock(ACCOUNT, GROUP) {
                            state.runGroupChange(ACCOUNT, GROUP) { throw MarmotKitException.GroupCatchingUp(GROUP) }
                        }
                    }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            val question = checkNotNull(state.groupChangeConfirmations.pending)
            assertEquals(GroupChangeCaution.CatchingUp, question.caution)
            assertEquals(1, catchUpRequests.size)
            val send = background.async { state.withGroupCommitLock(ACCOUNT, GROUP) { "sent" } }
            assertEquals("a send waited for the user's answer", "sent", withTimeout(SETTLE_MILLIS * 5) { send.await() })
            question.answer(proceed = false)
            assertTrue(change.await() is GroupChangeDeclinedException)
            assertEquals("free", state.withGroupCommitLock(ACCOUNT, GROUP) { "free" })
        }

    /** Acknowledgement and retry share one hold of the lock, so a competing change cannot spend the acknowledgement. */
    @Test
    fun acknowledgementAndRetryShareOneHoldOfTheLock() =
        runBlocking {
            val order = Collections.synchronizedList(mutableListOf<String>())
            val acknowledging = CountDownLatch(1)
            val finishAcknowledgement = CountDownLatch(1)
            val state =
                appState(
                    runtime { name ->
                        if (name == "catchUpGroup") return@runtime GroupCatchUpOutcomeFfi.STILL_BEHIND
                        if (name == "groupCommitDelivery") return@runtime null
                        check(name == "acknowledgeGroupCatchingUp") { "Unexpected native call: $name" }
                        acknowledging.countDown()
                        finishAcknowledgement.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        order += "acknowledge"
                        true
                    },
                )
            var attempts = 0
            // Called without holding the lock, as the profile paths once were: runGroupChange takes it itself.
            val change =
                background.async {
                    state.runGroupChange(ACCOUNT, GROUP) {
                        attempts += 1
                        if (attempts == 1) throw MarmotKitException.GroupCatchingUp(GROUP)
                        order += "retry"
                    }
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = true)
            assertTrue(acknowledging.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val competitor = background.async { state.withGroupCommitLock(ACCOUNT, GROUP) { order += "competitor" } }
            delay(SETTLE_MILLIS)
            assertFalse("another change took the lock between acknowledgement and retry", competitor.isCompleted)
            finishAcknowledgement.countDown()
            change.await()
            competitor.await()
            assertEquals(listOf("acknowledge", "retry", "competitor"), order)
        }

    /** An answer given after switching accounts never retries the previous account's change. */
    @Test
    fun anAnswerAfterAnAccountSwitchNeverRetriesTheOldChange() =
        runBlocking {
            val state = appState(runtime(::nothingOwed))
            var attempts = 0
            val change =
                background.async {
                    runCatching {
                        state.runGroupChange(ACCOUNT, GROUP) {
                            attempts += 1
                            throw MarmotKitException.GroupCatchingUp(GROUP)
                        }
                    }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            val question = checkNotNull(state.groupChangeConfirmations.pending)
            assertEquals(ACCOUNT, question.target.accountRef)
            switchActiveAccount(state, "bob")
            assertFalse(state.ownsGroupChange(question.target))
            awaitUntil { state.groupChangeConfirmations.pending == null }
            question.answer(proceed = true)
            assertTrue(change.await() is GroupChangeDeclinedException)
            assertEquals(1, attempts)
        }

    /** A question whose change stopped applying, such as a superseded avatar, is withdrawn without an answer. */
    @Test
    fun aQuestionWhoseChangeStoppedApplyingIsWithdrawn() =
        runBlocking {
            val state = appState(runtime(::nothingOwed))
            val wanted = AtomicBoolean(true)
            var attempts = 0
            val change =
                background.async {
                    runCatching {
                        state.runGroupChange(ACCOUNT, GROUP, stillWanted = { wanted.get() }) {
                            attempts += 1
                            throw MarmotKitException.GroupCatchingUp(GROUP)
                        }
                    }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending != null }
            wanted.set(false)
            awaitUntil { state.groupChangeConfirmations.pending == null }
            assertTrue(change.await() is GroupChangeDeclinedException)
            assertEquals(1, attempts)
        }

    /** When the owed-commit read fails, both cautions are asked before either is acknowledged. */
    @Test
    fun aFailedOwedCommitReadAsksAboutBothCautions() =
        runBlocking {
            val native = Collections.synchronizedList(mutableListOf<String>())
            val state =
                appState(
                    runtime { name ->
                        if (name == "catchUpGroup") return@runtime GroupCatchUpOutcomeFfi.TIMED_OUT
                        native += name
                        check(name == "groupCommitDelivery") { "Unexpected native call: $name" }
                        error("delivery state unavailable")
                    },
                )
            var attempts = 0
            val change =
                background.async {
                    runCatching {
                        state.runGroupChange(ACCOUNT, GROUP) {
                            attempts += 1
                            throw MarmotKitException.GroupCatchingUp(GROUP)
                        }
                    }.exceptionOrNull()
                }
            awaitUntil { state.groupChangeConfirmations.pending?.caution == GroupChangeCaution.CatchingUp }
            checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = true)
            awaitUntil { state.groupChangeConfirmations.pending?.caution == GroupChangeCaution.Undelivered }
            checkNotNull(state.groupChangeConfirmations.pending).answer(proceed = false)
            assertTrue(change.await() is GroupChangeDeclinedException)
            assertEquals("nothing was acknowledged", listOf("groupCommitDelivery"), native.distinct())
            assertEquals(1, attempts)
        }

    /** A change the user never asked for, such as cleaning up a superseded image, is refused without a question. */
    @Test
    fun aChangeTheUserNeverAskedForIsNeverAsked() =
        runBlocking {
            val state = appState(runtime(::nothingOwed))
            val refusal = MarmotKitException.GroupCatchingUp(GROUP)
            val failure =
                runCatching {
                    withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                        state.runGroupChange(ACCOUNT, GROUP, askUser = false) { throw refusal }
                    }
                }.exceptionOrNull()
            assertSame(refusal, failure)
            assertTrue(catchUpRequests.isEmpty())
            assertNull(state.groupChangeConfirmations.pending)
        }

    /** A refusal for an account that is not the active one cannot be asked about, so it is an ordinary failure. */
    @Test
    fun aRefusalForAnInactiveAccountIsAnOrdinaryFailure() =
        runBlocking {
            val state = appState(runtime(::nothingOwed))
            val refusal = MarmotKitException.GroupCatchingUp(GROUP)
            val failure =
                runCatching {
                    withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
                        state.runGroupChange("bob", GROUP) { throw refusal }
                    }
                }.exceptionOrNull()
            assertSame(refusal, failure)
            assertTrue(catchUpRequests.isEmpty())
            assertNull(state.groupChangeConfirmations.pending)
        }

    /** A change the user chose to wait on is reported nowhere, while any other failure is shown. */
    @Test
    fun aDeclinedChangeIsNeverPresentedAsAFailure() {
        val state = appState()
        state.presentFailure(
            R.string.group_action_add_members,
            "GROUP_CHANGE",
            GroupChangeDeclinedException(MarmotKitException.GroupCatchingUp(GROUP)),
        )
        assertNull(state.toast)
        state.presentFailure(R.string.group_action_add_members, "GROUP_CHANGE", IllegalStateException("refused"))
        assertEquals(AppText.Resource(R.string.group_action_add_members), state.toast?.title)
    }

    /** Models a persistent gap with no outstanding delivery. */
    private fun nothingOwed(name: String): Any? {
        if (name == "catchUpGroup") return GroupCatchUpOutcomeFfi.STILL_BEHIND
        check(name == "groupCommitDelivery") { "nothing else may reach the runtime: $name" }
        return null
    }

    /** Polls [done] for up to the test timeout. */
    private suspend fun awaitUntil(done: () -> Boolean) {
        withTimeout(TIMEOUT_SECONDS * MILLIS_PER_SECOND) {
            while (!done()) delay(POLL_MILLIS)
        }
    }

    /** Replaces the active account the way a switch does, without the native work around it. */
    @Suppress("UNCHECKED_CAST")
    private fun switchActiveAccount(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("activeAccountRef\$delegate")
        field.isAccessible = true
        (field.get(state) as MutableState<String?>).value = account
    }

    /** A runtime whose every call is answered by [answer] with the method's name. */
    private fun runtime(answer: (String) -> Any?): AppMarmotRuntime =
        AppMarmotRuntime(
            "test",
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                _,
                method,
                arguments,
                ->
                val name = method.name.substringBefore('-')
                if (name == "catchUpGroup") {
                    catchUpRequests.add(arguments.take(3))
                }
                answer(name)
            } as MarmotInterface,
        )

    private fun appState(runtime: AppMarmotRuntime? = null) =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { it },
            accounts =
                listOf(stateBAccount(ACCOUNT, ACCOUNT)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = runtime,
        )

    private companion object {
        const val ACCOUNT = "alice"
        const val GROUP = "group"
        const val TIMEOUT_SECONDS = 5L
        const val MILLIS_PER_SECOND = 1_000L
        const val POLL_MILLIS = 10L
        const val SETTLE_MILLIS = 200L
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
