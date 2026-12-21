package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkAttemptFfi
import dev.ipf.marmotkit.DeviceLinkAttemptStateFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Passive activity reads belong to one account and runtime and cannot publish after retirement. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceLinkActivityControllerTest {
    /** Records the account of each read and supplies a replaceable native response. */
    private class Native(
        var response: suspend () -> List<DeviceLinkAttemptFfi>? = { emptyList() },
    ) : DeviceLinkActivityNative {
        val accounts = mutableListOf<String>()

        /** Records the requested owner before executing the scripted native read. */
        override suspend fun deviceLinkActivity(accountRef: String): List<DeviceLinkAttemptFfi>? {
            accounts += accountRef
            return response()
        }
    }

    /** No activity is available before the first read; a success publishes the native rows unchanged. */
    @Test
    fun successfulReadPublishesActivityForItsAccount() =
        runTest {
            val rows = listOf(attempt("first"), attempt("second"))
            val native = Native { rows }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            assertNull(controller.attempts)
            assertTrue(native.accounts.isEmpty())
            controller.refresh()
            assertEquals(rows, controller.attempts)
            assertEquals(listOf(ACCOUNT), native.accounts)
        }

    /** An unavailable read clears previously displayed security activity. */
    @Test
    fun unavailableReadClearsPreviousActivity() =
        runTest {
            val native = Native { listOf(attempt("previous")) }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            native.response = { null }
            controller.refresh()
            assertNull(controller.attempts)
        }

    /** An available empty response replaces previous rows without becoming an unavailable read. */
    @Test
    fun emptyReadReplacesPreviousActivity() =
        runTest {
            val native = Native { listOf(attempt("previous")) }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            native.response = { emptyList() }
            controller.refresh()
            assertEquals(emptyList<DeviceLinkAttemptFfi>(), controller.attempts)
        }

    /** Failure hides stale activity, and a later successful read restores the current rows. */
    @Test
    fun failedReadClearsActivityAndAllowsRetry() =
        runTest {
            val native = Native { listOf(attempt("previous")) }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            native.response = { error("Activity unavailable") }
            controller.refresh()
            assertNull(controller.attempts)
            val recovered = listOf(attempt("recovered"))
            native.response = { recovered }
            controller.refresh()
            assertEquals(recovered, controller.attempts)
        }

    /** A failure on the first read leaves activity unavailable. */
    @Test
    fun firstReadFailureLeavesActivityUnavailable() =
        runTest {
            val controller = DeviceLinkActivityController(ACCOUNT, Native { error("Offline") })
            controller.refresh()
            assertNull(controller.attempts)
        }

    /** Cancellation reaches the caller and does not masquerade as an unavailable native response. */
    @Test
    fun cancellationPropagatesWithoutClearingActivity() =
        runTest {
            val rows = listOf(attempt("previous"))
            val native = Native { rows }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            val cancellation = CancellationException("Screen closed")
            native.response = { throw cancellation }
            val result = runCatching { controller.refresh() }
            assertSame(cancellation, result.exceptionOrNull())
            assertEquals(rows, controller.attempts)
        }

    /** Only this account's incoming-activity event triggers the passive read. */
    @Test
    fun onlyOwningAccountActivityEventsRefresh() =
        runTest {
            val native = Native { listOf(attempt("event")) }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.onEvent(MarmotEventFfi.DeviceLinkActivityChanged("own-id", "other-account"))
            controller.onEvent(MarmotEventFfi.DeviceLinkChanged("own-id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.LinkedDevicesChanged("own-id", ACCOUNT))
            controller.onEvent(MarmotEventFfi.KeyPackageRefreshOverdueChanged("own-id", ACCOUNT))
            assertTrue(native.accounts.isEmpty())
            assertNull(controller.attempts)
            controller.onEvent(MarmotEventFfi.DeviceLinkActivityChanged("own-id", ACCOUNT))
            assertEquals(listOf(ACCOUNT), native.accounts)
            assertEquals(listOf(attempt("event")), controller.attempts)
        }

    /** A retired owner never enters native code through either direct refresh or invalidation. */
    @Test
    fun retirementBeforeReadPreventsNativeCalls() =
        runTest {
            val native = Native { error("Retired owner entered native code") }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.retire()
            controller.refresh()
            controller.onEvent(MarmotEventFfi.DeviceLinkActivityChanged("own-id", ACCOUNT))
            assertTrue(native.accounts.isEmpty())
            assertNull(controller.attempts)
        }

    /** A native success that cannot be cancelled still cannot publish after retirement. */
    @Test
    fun nonCancellableSuccessAfterRetirementIsIgnored() =
        runTest {
            val shown = listOf(attempt("shown"))
            val native = Native { shown }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            val release = CompletableDeferred<Unit>()
            native.response = {
                withContext(NonCancellable) {
                    release.await()
                    listOf(attempt("late"))
                }
            }
            val read = launch { controller.refresh() }
            runCurrent()
            controller.retire()
            release.complete(Unit)
            read.join()
            assertEquals(shown, controller.attempts)
            assertEquals(listOf(ACCOUNT, ACCOUNT), native.accounts)
        }

    /** A late failure cannot clear the retired owner's previously published state. */
    @Test
    fun nonCancellableFailureAfterRetirementIsIgnored() =
        runTest {
            val shown = listOf(attempt("shown"))
            val native = Native { shown }
            val controller = DeviceLinkActivityController(ACCOUNT, native)
            controller.refresh()
            val release = CompletableDeferred<Unit>()
            native.response = {
                withContext(NonCancellable) {
                    release.await()
                    error("Late native failure")
                }
            }
            val read = launch { controller.refresh() }
            runCurrent()
            controller.retire()
            release.complete(Unit)
            read.join()
            assertEquals(shown, controller.attempts)
        }

    /** Changing accounts retires pending work and starts the replacement with no inherited activity. */
    @Test
    fun accountReplacementIsIsolated() = runTest { verifyReplacement("replacement-account") }

    /** Replacing the runtime for the same account has the same isolation as changing accounts. */
    @Test
    fun runtimeReplacementIsIsolated() = runTest { verifyReplacement(ACCOUNT) }

    /** Releases an old native read after the replacement has already published its own current rows. */
    private suspend fun TestScope.verifyReplacement(replacementAccount: String) {
        val release = CompletableDeferred<Unit>()
        val oldNative =
            Native {
                withContext(NonCancellable) {
                    release.await()
                    listOf(attempt("old-runtime"))
                }
            }
        val previous = DeviceLinkActivityController(ACCOUNT, oldNative)
        val read = launch { previous.refresh() }
        runCurrent()
        previous.retire()
        val currentRows = listOf(attempt("replacement-runtime"))
        val currentNative = Native { currentRows }
        val replacement = DeviceLinkActivityController(replacementAccount, currentNative)
        assertNull(replacement.attempts)
        replacement.refresh()
        release.complete(Unit)
        read.join()
        previous.refresh()
        assertNull(previous.attempts)
        assertEquals(currentRows, replacement.attempts)
        assertEquals(listOf(ACCOUNT), oldNative.accounts)
        assertEquals(listOf(replacementAccount), currentNative.accounts)
    }

    private companion object {
        const val ACCOUNT = "activity-account"

        /** Creates one opaque incoming request without introducing pairing state. */
        fun attempt(id: String) = DeviceLinkAttemptFfi(id, 1uL, DeviceLinkAttemptStateFfi.Pending)
    }
}
