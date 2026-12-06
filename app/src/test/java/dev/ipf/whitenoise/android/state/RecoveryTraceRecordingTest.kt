package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrace
import java.lang.reflect.Proxy
import java.util.Collections

/** Recovery work runs inside its fixed platform trace sections, read from Robolectric's trace recorder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryTraceRecordingTest {
    /** Each reachable controller entry point runs its native catch-up inside the section named for its trigger. */
    @Test
    fun catchUpEntryPointsRunNativeWorkInsideTheirTriggerSection() =
        runBlocking {
            val sectionsDuringCatchUp = Collections.synchronizedList(mutableListOf<Set<String>>())
            val state = appState { sectionsDuringCatchUp += openRecoverySections() }

            completeWithMainLooper { state.catchUpAccounts() }
            completeWithMainLooper { state.launchCatchUpAccounts().await() }
            completeWithMainLooper { state.pushWakeRecovery.catchUpAfterNetworkReconnect() }

            assertEquals(
                listOf(
                    setOf(RecoveryTraceSection.catchUp(PerformanceTrigger.EXPLICIT)),
                    setOf(RecoveryTraceSection.catchUp(PerformanceTrigger.CHAT_LIST_READINESS)),
                    setOf(RecoveryTraceSection.catchUp(PerformanceTrigger.NETWORK_RECONNECT)),
                ),
                sectionsDuringCatchUp.toList(),
            )
            assertTrue(openRecoverySections().isEmpty())
        }

    /** A network recovery attempt runs its receiver and catch-up work inside the fixed attempt section. */
    @Test
    fun networkRecoveryAttemptRunsInsideItsFixedSection() =
        runTest {
            var sectionsDuringCatchUp: Set<String>? = null
            val coordinator =
                NotificationNetworkRecoveryCoordinator(
                    scope = this,
                    shouldContinue = { true },
                    wakeDurableOutbound = { true },
                    ensureNotificationReceiverActive = { true },
                    catchUpAccounts = {
                        sectionsDuringCatchUp = openRecoverySections()
                        AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                    },
                    awaitRetry = { _, _ -> },
                    onDrainCompleted = {},
                    diagnostics =
                        NotificationNetworkRecoveryDiagnostics(
                            nowMillis = { 0L },
                            traceFactory = { null },
                            traceRecorder = { _, _, _, _, _, _, _ -> },
                        ),
                )

            coordinator.noteNetworkRestored(1L)
            advanceUntilIdle()

            assertEquals(setOf(RecoveryTraceSection.NETWORK_RECOVERY_ATTEMPT), sectionsDuringCatchUp)
            assertTrue(openRecoverySections().isEmpty())
        }

    /** Enables Robolectric's platform trace recorder, which [RecoveryTrace] reads through androidx.tracing. */
    @Before
    fun enableTracing() {
        ShadowTrace.reset()
        ShadowTrace.setEnabled(true)
    }

    /** Clears recorded sections so later tests start from an empty trace. */
    @After
    fun resetTracing() {
        ShadowTrace.reset()
    }

    /** The recovery async sections open right now. */
    private fun openRecoverySections(): Set<String> =
        ShadowTrace
            .getCurrentAsyncSections()
            .map { it.sectionName }
            .filter { it.startsWith("WhiteNoise.recovery.") }
            .toSet()

    /** Runs [block] off runBlocking's children and idles the main looper until it completes. */
    private suspend fun completeWithMainLooper(block: suspend () -> Unit) {
        val work = CoroutineScope(Job()).async(start = CoroutineStart.UNDISPATCHED) { block() }
        withTimeout(TIMEOUT_MILLIS) {
            while (!work.isCompleted) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(POLL_MILLIS)
            }
        }
        work.await()
    }

    /** One signed-in account whose runtime reports each native catch-up to [onCatchUp]. */
    private fun appState(onCatchUp: () -> Unit) =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
            accountIdHexResolver = { ConversationTimelineTestIds.ACCOUNT_ID },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ConversationTimelineTestIds.ACCOUNT_REF,
                        accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
            initialMarmotRuntime =
                AppMarmotRuntime(
                    "test",
                    Proxy.newProxyInstance(
                        MarmotInterface::class.java.classLoader,
                        arrayOf(MarmotInterface::class.java),
                    ) { _, method, _ ->
                        when (val name = method.name.substringBefore('-')) {
                            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                            "catchUpAccounts" -> onCatchUp()
                            else -> error("Unexpected native call: $name")
                        }
                    } as MarmotInterface,
                ),
        )

    private companion object {
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 10L
    }
}
