package dev.ipf.whitenoise.android.ui.onboarding.setup

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.maintenanceAccountRefs
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Covers the rereads that bring back a signed-in profile after its setup state could not be read. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountSetupReadRetryTest {
    private val native = SetupReads()
    private val active = account("active")
    private val other = account("other")
    private val state = appState(listOf(active, other))
    private val setup get() = state.accountSetup

    /** The app's own retry recovers a background profile with no account refresh and without opening the profile. */
    @Test fun failedProfileRecoversWithoutAccountRefresh() {
        native.failing += other.label
        acceptAccounts()
        assertFalse(setup.eligible(other))
        native.failing.clear()
        native.calls.clear()

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SETUP_READ_RETRY_DELAYS_MILLIS.first()))
        awaitOnMain("the profile to recover") { setup.eligible(other) }
        awaitOnMain("the unread counts of the recovered profile") { "accountUnreadSummary" in native.calls }

        assertEquals(listOf(active.label, other.label), state.maintenanceAccountRefs())
        assertEquals("only the failed profile is reread", listOf(other.label), native.recoveryReads())
        assertFalse("listAccounts" in native.calls)
    }

    /** The waits grow to their cap and then stop, and a later account refresh starts them again. */
    @Test fun repeatedFailuresWaitLongerAndStopAtTheCap() =
        runTest {
            val readTimes = mutableListOf<Long>()
            native.failing += other.label
            acceptAccounts()
            native.onRecoveryRead = { readTimes += currentTime }
            val retry = retry()

            retry.restart()
            advanceTimeBy(Duration.ofHours(6).toMillis())

            assertEquals(SETUP_READ_RETRY_DELAYS_MILLIS.sorted(), SETUP_READ_RETRY_DELAYS_MILLIS)
            assertEquals(SETUP_READ_RETRY_DELAYS_MILLIS.runningReduce(Long::plus), readTimes)

            readTimes.clear()
            retry.restart()
            advanceTimeBy(SETUP_READ_RETRY_DELAYS_MILLIS.first() + 1)
            assertEquals(1, readTimes.size)
        }

    /** Profiles that were read, pending or in need of recovery cost no timer and no read. */
    @Test fun nothingRunsWhenNoReadFailed() =
        runTest {
            native.recovery += other.label
            acceptAccounts()
            native.calls.clear()

            retry().restart()

            assertFalse(coroutineContext[Job]!!.children.any { it.isActive })
            advanceTimeBy(Duration.ofHours(6).toMillis())
            assertEquals(emptyList<String>(), native.recoveryReads())
        }

    /** A profile that signs out or is being wiped while the retry waits is not read again. */
    @Test fun signedOutProfileIsNotReread() =
        runTest {
            native.failing += other.label
            acceptAccounts()
            native.calls.clear()
            val retry = retry()

            retry.restart()
            state.accountSession.teardownSuppression.suppressing(other.label) {
                advanceTimeBy(SETUP_READ_RETRY_DELAYS_MILLIS.first() + 1)
            }
            assertEquals("a profile being wiped", emptyList<String>(), native.recoveryReads())

            retry.restart()
            setAccounts(listOf(active, other.copy(signedOut = true)))
            advanceTimeBy(Duration.ofHours(6).toMillis())
            assertEquals("a signed-out profile", emptyList<String>(), native.recoveryReads())
        }

    /** A sign-out that lands during a reread keeps the late result from making the profile eligible. */
    @Test fun signOutDuringRereadDiscardsTheResult() =
        runTest {
            var recovered = 0
            native.failing += other.label
            acceptAccounts()
            native.failing.clear()
            native.onRecoveryRead = { setAccounts(listOf(active, other.copy(signedOut = true))) }

            retry { recovered += 1 }.restart()
            advanceTimeBy(Duration.ofHours(6).toMillis())

            assertEquals(0, recovered)
            assertFalse(setup.eligible(other))
        }

    /** Cancelling the owner's scope ends the retry, and a newer list replaces it instead of adding a second one. */
    @Test fun retryEndsWithItsScopeAndNeverRunsTwice() =
        runTest {
            native.failing += other.label
            acceptAccounts()
            native.calls.clear()
            val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
            val retry = retry(scope)

            repeat(3) { retry.restart() }
            advanceTimeBy(SETUP_READ_RETRY_DELAYS_MILLIS.first() + 1)
            assertEquals(1, native.recoveryReads().size)

            scope.cancel()
            advanceTimeBy(Duration.ofHours(6).toMillis())
            assertEquals(1, native.recoveryReads().size)
        }

    /** Builds a retry on virtual time, separate from the app's own one, which waits on the paused main looper. */
    private fun TestScope.retry(
        scope: CoroutineScope = this,
        onRecovered: () -> Unit = {},
    ) = AccountSetupReadRetry(setup, scope, StandardTestDispatcher(testScheduler), onRecovered)

    /** Reads and publishes the setup state of every account, as an account refresh does. */
    private fun acceptAccounts() = runBlocking { setup.acceptAccounts(setup.accountsState(state.accounts)) }

    /** Runs main-thread work until [done], because native reads finish on a background dispatcher. */
    private fun awaitOnMain(
        what: String,
        done: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (!done()) {
            assertTrue("timed out waiting for $what; native calls: ${native.calls}", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    /** Publishes [accounts] without a setup read, as a sign-out does when its refresh fails. */
    private fun setAccounts(accounts: List<AccountSummaryFfi>) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setAccounts", List::class.java)
            .apply { isAccessible = true }
            .invoke(state, accounts)
    }

    /** Attaches the fake runtime without starting Android platform services. */
    private fun appState(accounts: List<AccountSummaryFfi>): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return UiOtherFixtures.appState(context, active.label, accounts = accounts).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = native.marmot))
        }
    }

    /** Creates one local signer account with a stable synthetic identity. */
    private fun account(label: String) = UiOtherFixtures.account(label, label.padEnd(64, 'a').take(64))

    /** Answers setup reads and records every native call by name, with the account for recovery reads. */
    private class SetupReads {
        val failing: MutableSet<String> = mutableSetOf()
        val recovery: MutableSet<String> = mutableSetOf()
        val calls = CopyOnWriteArrayList<String>()
        var onRecoveryRead: () -> Unit = {}

        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, arguments ->
                val account = arguments?.firstOrNull() as? String
                when (method.name) {
                    "onboardingRecoveryRequired" -> {
                        calls += "$RECOVERY_READ$account"
                        onRecoveryRead()
                        if (account in failing) error("unreadable recovery marker")
                        account in recovery
                    }
                    "onboardingSnapshot" -> null
                    "accountUnreadSummary", "chatList" -> {
                        calls += method.name
                        emptyList<Any>()
                    }
                    "toString" -> "AccountSetupReadRetryMarmotFake"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === arguments?.firstOrNull()
                    else -> {
                        calls += method.name.substringBefore('-')
                        error("Unexpected Marmot call: ${method.name}")
                    }
                }
            } as MarmotInterface

        /** The accounts whose recovery state was read, in order. */
        fun recoveryReads(): List<String> =
            calls
                .filter { it.startsWith(RECOVERY_READ) }
                .map { it.removePrefix(RECOVERY_READ) }

        private companion object {
            const val RECOVERY_READ = "recovery:"
        }
    }
}
