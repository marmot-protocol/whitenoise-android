package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRecoveryStatusFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.state.AccountCatchUpOutcome
import dev.ipf.whitenoise.android.state.AccountCatchUpResult
import dev.ipf.whitenoise.android.state.ChatListConnectionOwner
import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ChatListConnectionState
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.GroupSyncStatus
import dev.ipf.whitenoise.android.state.beginReadinessRefresh
import dev.ipf.whitenoise.android.state.messageRecovery
import dev.ipf.whitenoise.android.ui.navigation.ShellNavDisplay
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class ChatListConnectivityLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** A retained list ignores background route updates and reconciles the latest value at START. */
    @Test
    fun activeNetworkRefreshWaitsForTheListToStartAgain() {
        val lifecycleOwner = StartedLifecycleOwner()
        val online = ConnectivitySignals(hasValidatedInternet = true, relaysConnected = true, hasActiveNetwork = true)
        val offline = online.copy(hasValidatedInternet = false, relaysConnected = false, hasActiveNetwork = false)
        val signals = MutableStateFlow(online)
        val updates = mutableListOf<Boolean>()
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                ActiveNetworkRefreshEffect(Unit, "account", 0, signals) { updates += it }
            }
        }
        composeRule.runOnIdle {
            assertEquals(emptyList<Boolean>(), updates)
            lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            signals.value = offline
        }
        composeRule.runOnIdle {
            assertEquals("stopped", emptyList<Boolean>(), updates)
            lifecycleOwner.handle(Lifecycle.Event.ON_START)
        }
        composeRule.runOnIdle {
            assertEquals(listOf(false), updates)
            signals.value = online
        }
        composeRule.runOnIdle { assertEquals(listOf(false, true), updates) }
    }

    /** A STOP/START cycle with no relay sample still revalidates once on resume, with no visible banner. */
    @Test fun healthyStopStartWithZeroRelaySampleRevalidatesWithoutRenderingAConnectivityTransition() {
        val fixture = HealthyResumeFixture()
        composeRule.setContent { fixture.Content() }
        composeRule.waitForIdle()
        val revalidationsBeforeResume = fixture.revalidationCount
        val foregroundBeforeResume = fixture.foregroundCount
        val relayBeforeResume = fixture.relayCount
        composeRule.runOnUiThread {
            fixture.lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            fixture.lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            fixture.lifecycleOwner.handle(Lifecycle.Event.ON_START)
            fixture.lifecycleOwner.handle(Lifecycle.Event.ON_RESUME)
        }
        composeRule.waitForIdle()
        assertEquals(revalidationsBeforeResume + 1, fixture.revalidationCount)
        assertEquals(foregroundBeforeResume + 1, fixture.foregroundCount)
        assertEquals("resume must not manufacture a relay edge", relayBeforeResume, fixture.relayCount)
        assertTrue(fixture.renderedStates.isNotEmpty())
        assertTrue(
            "no committed warm-resume state is Connecting or JustConnected",
            fixture.renderedStates.all { it == ConnectivityBannerState.Hidden },
        )
        assertEquals(ChatListConnectionPhase.Validating, fixture.connectionState.value.phase)
        composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).assertIsNotDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.connectivity_connecting)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.connectivity_connected)).assertDoesNotExist()
    }

    /**
     * The steady connected poll keeps ticking at its 15s cadence in the foreground, stops entirely
     * through STOP however long that lasts, and resumes with one fresh sample on START rather than
     * waiting out another full cadence (#2815).
     */
    @Test fun steadyConnectedPollSuspendsThroughStopAndResumesWithOneFreshSample() {
        val lifecycleOwner = StartedLifecycleOwner()
        var refreshCount = 0
        val relaysConnectedFlow = MutableStateFlow(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val foregroundEpoch = rememberConnectivityForegroundEpoch()
                RelayConnectivityPollingEffect(
                    effectOwner = Unit,
                    displayed = ConnectivityBannerState.Hidden,
                    foregroundEpoch = foregroundEpoch,
                    connectivitySignals = {
                        ConnectivitySignals(
                            hasValidatedInternet = true,
                            relaysConnected = true,
                            hasActiveNetwork = true,
                        )
                    },
                    relaysConnectedFlow = relaysConnectedFlow,
                    refreshRelayConnectivity = { refreshCount += 1 },
                    revalidateConnectionReadiness = {},
                )
            }
        }
        composeRule.waitForIdle()
        // The steady cadence races a merged flow inside withTimeoutOrNull; this harness's virtual
        // scheduler can advance through that race once while otherwise idle, so the exact count this
        // far is not the claim under test — only the two deltas below are.
        val countBeforeStop = refreshCount
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(CONNECTIVITY_RELAY_STEADY_POLL_MILLIS * 4)
        composeRule.waitForIdle()
        assertEquals("no poll during STOP, however long it lasts", countBeforeStop, refreshCount)
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_START)
            lifecycleOwner.handle(Lifecycle.Event.ON_RESUME)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals(
            "resume takes exactly one fresh sample immediately, not after another interval",
            countBeforeStop + 1,
            refreshCount,
        )
    }

    /**
     * The fast 2s problem-state cadence is suspended the same way, and the readiness nudge it can
     * trigger never fires while stopped even though relays read down the whole time (#2815).
     */
    @Test fun fastDisconnectedPollAndReadinessNudgeSuspendThroughStop() {
        val lifecycleOwner = StartedLifecycleOwner()
        var refreshCount = 0
        var revalidateCount = 0
        val relaysConnectedFlow = MutableStateFlow(false)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val foregroundEpoch = rememberConnectivityForegroundEpoch()
                RelayConnectivityPollingEffect(
                    effectOwner = Unit,
                    displayed = ConnectivityBannerState.Offline,
                    foregroundEpoch = foregroundEpoch,
                    connectivitySignals = {
                        ConnectivitySignals(
                            hasValidatedInternet = false,
                            relaysConnected = false,
                            hasActiveNetwork = true,
                        )
                    },
                    relaysConnectedFlow = relaysConnectedFlow,
                    refreshRelayConnectivity = { refreshCount += 1 },
                    revalidateConnectionReadiness = { revalidateCount += 1 },
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, refreshCount)
        assertTrue("relays down with usable internet nudges readiness", revalidateCount >= 1)
        val revalidationsBeforeStop = revalidateCount
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        val refreshesAtStop = refreshCount
        composeRule.mainClock.advanceTimeBy(CONNECTIVITY_RELAY_POLL_MILLIS * 10)
        composeRule.waitForIdle()
        assertEquals("no fast-cadence poll during STOP", refreshesAtStop, refreshCount)
        assertEquals("no readiness nudge during STOP", revalidationsBeforeStop, revalidateCount)
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_START)
            lifecycleOwner.handle(Lifecycle.Event.ON_RESUME)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals("resume takes one fresh sample", refreshesAtStop + 1, refreshCount)
        assertTrue(
            "resume re-nudges readiness against the current condition",
            revalidateCount > revalidationsBeforeStop,
        )
    }

    /**
     * A retained composition whose effect owner changes while stopped — the chat-list controller
     * being replaced by an account switch — still polls nothing until START, then takes one fresh
     * sample under the new owner (#2815).
     */
    @Test fun ownerReplacedWhileStoppedStillWaitsForStartBeforePolling() {
        val lifecycleOwner = StartedLifecycleOwner()
        var refreshCount = 0
        var owner by mutableStateOf("account-a")
        val relaysConnectedFlow = MutableStateFlow(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val foregroundEpoch = rememberConnectivityForegroundEpoch()
                RelayConnectivityPollingEffect(
                    effectOwner = owner,
                    displayed = ConnectivityBannerState.Hidden,
                    foregroundEpoch = foregroundEpoch,
                    connectivitySignals = {
                        ConnectivitySignals(
                            hasValidatedInternet = true,
                            relaysConnected = true,
                            hasActiveNetwork = true,
                        )
                    },
                    relaysConnectedFlow = relaysConnectedFlow,
                    refreshRelayConnectivity = { refreshCount += 1 },
                    revalidateConnectionReadiness = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, refreshCount)
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        val countAtStop = refreshCount
        composeRule.runOnUiThread { owner = "account-b" }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(CONNECTIVITY_RELAY_STEADY_POLL_MILLIS * 2)
        composeRule.waitForIdle()
        assertEquals("the new owner's effect still polls nothing while stopped", countAtStop, refreshCount)
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_START)
            lifecycleOwner.handle(Lifecycle.Event.ON_RESUME)
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
        assertEquals("the new owner takes its own fresh sample on resume", countAtStop + 1, refreshCount)
    }

    /**
     * The chat list leaves composition while a conversation is open and returns in a new shell scene
     * with its own lifecycle. Coming back within the same foreground must not read as a resume,
     * because each foreground revalidation starts an account catch-up; a real STOP/START while the
     * list was away still revalidates once on its return.
     */
    @Test fun returningToTheListRevalidatesOnlyAfterARealForeground() {
        val lifecycleOwner = StartedLifecycleOwner()
        val owner = Any()
        var listShown by mutableStateOf(true)
        var foregroundCount = 0
        var sceneOwner: LifecycleOwner? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                if (listShown) {
                    ShellNavDisplay(stack = listOf(ShellRoute.Chats)) {
                        sceneOwner = LocalLifecycleOwner.current
                        ConnectivityEdgeRefreshEffects(
                            effectOwner = owner,
                            activeAccountRef = ACCOUNT,
                            runtimeGeneration = RUNTIME_GENERATION,
                            hasValidatedInternet = true,
                            relaysConnected = true,
                            foregroundEpoch = rememberConnectivityForegroundEpoch(),
                            revalidateConnectionReadiness = { error("explicit sources must be used") },
                            revalidateOnForeground = { foregroundCount += 1 },
                            revalidateOnRelaySample = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertNotSame("the shell gives the list its own scene lifecycle", lifecycleOwner, sceneOwner)
        assertEquals("the first composition revalidates the foreground it starts in", 1, foregroundCount)
        repeat(2) {
            composeRule.runOnUiThread { listShown = false }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { listShown = true }
            composeRule.waitForIdle()
        }
        assertEquals("returning within the same foreground is not a resume", 1, foregroundCount)
        composeRule.runOnUiThread { listShown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            lifecycleOwner.handle(Lifecycle.Event.ON_PAUSE)
            lifecycleOwner.handle(Lifecycle.Event.ON_STOP)
            lifecycleOwner.handle(Lifecycle.Event.ON_START)
            lifecycleOwner.handle(Lifecycle.Event.ON_RESUME)
            listShown = true
        }
        composeRule.waitForIdle()
        assertEquals("a resume while the list was away revalidates once on return", 2, foregroundCount)
    }

    /**
     * Settings keeps the shell in place and replaces only the list's content, so the list leaves
     * composition and returns under the same host. That return is not a resume either.
     */
    @Test fun returningFromSettingsInTheSameShellDoesNotRevalidate() {
        val lifecycleOwner = StartedLifecycleOwner()
        val owner = Any()
        var stack by mutableStateOf(listOf<ShellRoute>(ShellRoute.Chats))
        var foregroundCount = 0
        var listCompositions = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                ShellNavDisplay(stack = stack) { route ->
                    if (route == ShellRoute.Chats) {
                        DisposableEffect(Unit) {
                            listCompositions += 1
                            onDispose {}
                        }
                        ConnectivityEdgeRefreshEffects(
                            effectOwner = owner,
                            activeAccountRef = ACCOUNT,
                            runtimeGeneration = RUNTIME_GENERATION,
                            hasValidatedInternet = true,
                            relaysConnected = true,
                            foregroundEpoch = rememberConnectivityForegroundEpoch(),
                            revalidateConnectionReadiness = { error("explicit sources must be used") },
                            revalidateOnForeground = { foregroundCount += 1 },
                            revalidateOnRelaySample = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals("the first composition revalidates the foreground it starts in", 1, foregroundCount)
        repeat(2) {
            composeRule.runOnUiThread { stack = listOf(ShellRoute.Chats, ShellRoute.Settings(detail = null)) }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { stack = listOf(ShellRoute.Chats) }
            composeRule.waitForIdle()
        }
        assertEquals("the list left composition under Settings and returned each time", 3, listCompositions)
        assertEquals("returning from Settings within the same foreground is not a resume", 1, foregroundCount)
    }

    /**
     * Readiness and message recovery are separate facts (#5280). A local chat-list update and an ordinary catch-up
     * return each make the connection ready, but the list keeps showing that it is catching up until a recovery status
     * read that began after this reconnect reports nothing left to recover. A read already in flight when readiness
     * arrived cannot settle it, and a second reconnect needs its own read.
     */
    @Test fun reconnectKeepsCatchingUpUntilAFreshRecoveryReadSettles() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        composeRule.runOnUiThread { fixture.owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L) }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Connecting, fixture.renderedStates.last())
        val staleRead = fixture.takeRead()

        // A chat-list window or group update (a draft edit, a mute expiry) only proves the connection.
        composeRule.runOnUiThread { fixture.owner.noteLiveUpdate(fixture.owner.state) }
        composeRule.waitForIdle()
        assertEquals(ChatListConnectionPhase.Ready, fixture.owner.state.phase)
        fixture.assertCatchingUp()

        // The read that was already running when readiness arrived describes the time before the reconnect.
        composeRule.runOnUiThread { staleRead.complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = true)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()

        // A second reconnect: the catch-up return makes the connection ready but does not prove recovery.
        fixture.renderedStates.clear()
        composeRule.runOnUiThread {
            fixture.online = false
            fixture.owner.invalidate(PerformancePhase.CONNECTION_NETWORK_LOST)
        }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Offline, fixture.renderedStates.last())
        composeRule.runOnUiThread {
            fixture.online = true
            fixture.owner.refresh(presentAttempt = true)
        }
        composeRule.waitForIdle()
        assertEquals(1, fixture.catchUpRequests)
        assertEquals(ChatListConnectionPhase.Ready, fixture.owner.state.phase)
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /** A pending reconnect never carries over to another account, and the new account needs its own read. */
    @Test fun accountSwitchDuringCatchingUpNeedsTheNewAccountsOwnRead() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        composeRule.runOnUiThread {
            fixture.owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
            fixture.owner.noteLiveUpdate(fixture.owner.state)
        }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        composeRule.runOnUiThread {
            fixture.accountRef = OTHER_ACCOUNT
            fixture.owner.reset(OTHER_ACCOUNT, bindEpoch = 2L)
        }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Hidden, fixture.renderedStates.last())
        composeRule.runOnUiThread {
            fixture.owner.beginSessionAttempt(OTHER_ACCOUNT, bindEpoch = 2L)
            fixture.owner.noteLiveUpdate(fixture.owner.state)
        }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /** A real readiness owner and recovery status reader behind the production banner presentation. */
    private inner class RecoveryFixture {
        var online by mutableStateOf(true)
        var accountRef by mutableStateOf(ACCOUNT)
        var catchUpRequests = 0
        private var recoveryReadRequests = 0

        /** Each running read, with how many reconnects had asked for a read when it began. */
        private val reads = ArrayDeque<Pair<CompletableDeferred<AccountRecoveryStatusFfi>, Int>>()
        val renderedStates = mutableListOf<ConnectivityBannerState>()
        val groupSync = GroupSyncStatus(clock = { 0L })
        val owner =
            ChatListConnectionOwner(
                runtimeGeneration = { RUNTIME_GENERATION },
                hasValidatedInternet = { online },
                launchCatchUpRequest = {
                    catchUpRequests += 1
                    CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                },
                hasCurrentSubscriptions = { true },
            )

        /** Mounts the visible account's recovery reads and the banner, recording every committed state. */
        @Composable
        @Suppress("FunctionNaming")
        fun Content() {
            val account = accountRef
            LaunchedEffect(account) {
                groupSync.runReads(account) {
                    val read = CompletableDeferred<AccountRecoveryStatusFfi>()
                    reads.addLast(read to recoveryReadRequests)
                    read.await()
                }
            }
            val target =
                connectivityBannerTarget(
                    hasValidatedInternet = online,
                    activeAccountRef = account,
                    runtimeGeneration = RUNTIME_GENERATION,
                    connectionState = owner.state,
                )
            val displayed =
                rememberConnectivityBannerPresentation(
                    owner = owner,
                    accountRef = account,
                    runtimeGeneration = RUNTIME_GENERATION,
                    target = target,
                    recoveryEvidence = { floor -> groupSync.factsFor(account).messageRecovery(floor) },
                    requestRecoveryRead = {
                        recoveryReadRequests += 1
                        groupSync.requestRecoveryRead()
                    },
                ).displayed
            SideEffect { renderedStates.add(displayed) }
            WhiteNoiseTheme { ChatListInlineConnectivityIndicator(displayed) }
        }

        /** The oldest recovery status read still waiting for MDK. */
        fun takeRead(): CompletableDeferred<AccountRecoveryStatusFfi> = takeReadWithStart().first

        private fun takeReadWithStart(): Pair<CompletableDeferred<AccountRecoveryStatusFfi>, Int> {
            var read: Pair<CompletableDeferred<AccountRecoveryStatusFfi>, Int>? = null
            composeRule.runOnUiThread { read = reads.removeFirstOrNull() }
            return checkNotNull(read) { "no recovery status read is running" }
        }

        /** The list shows catching up, announces it, and has not claimed a completed reconnect. */
        fun assertCatchingUp() {
            assertEquals(ConnectivityBannerState.CatchingUp, renderedStates.last())
            assertFalse(ConnectivityBannerState.JustConnected in renderedStates)
            composeRule.onNodeWithText(context.getString(R.string.connectivity_catching_up)).assertExists()
            composeRule.onNodeWithText(context.getString(R.string.connectivity_connected)).assertDoesNotExist()
        }

        /**
         * MDK reports nothing catching up. Reads that began before the latest reconnect asked for one leave the list
         * catching up; the first read that began after it flashes Connected and then clears.
         */
        fun settleWithFreshRead() {
            composeRule.runOnUiThread {
                groupSync.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged("account-id", accountRef))
            }
            composeRule.waitForIdle()
            repeat(MAX_READS_TO_SETTLE) {
                val (read, requestsAtStart) = takeReadWithStart()
                composeRule.runOnUiThread { read.complete(recoveryStatus(catchingUp = false)) }
                composeRule.waitForIdle()
                if (requestsAtStart == recoveryReadRequests) {
                    assertTrue(ConnectivityBannerState.JustConnected in renderedStates)
                    assertEquals(ConnectivityBannerState.Hidden, renderedStates.last())
                    return
                }
                assertCatchingUp()
            }
            error("no recovery status read began after the reconnect")
        }
    }

    private fun recoveryStatus(catchingUp: Boolean): AccountRecoveryStatusFfi {
        val groups = if (catchingUp) listOf("abcdef01") else emptyList()
        return AccountRecoveryStatusFfi(groups, false, emptyList())
    }

    /** Retained readiness and source counters around the production lifecycle effects. */
    private class HealthyResumeFixture {
        val lifecycleOwner = StartedLifecycleOwner()
        val connectionState =
            mutableStateOf(
                ChatListConnectionState(
                    accountRef = ACCOUNT,
                    runtimeGeneration = RUNTIME_GENERATION,
                    bindEpoch = 2L,
                    sessionAttemptId = 3L,
                    evidenceEpoch = 4L,
                    phase = ChatListConnectionPhase.Ready,
                ),
            )
        var foregroundCount = 0
        var relayCount = 0
        val revalidationCount: Int get() = foregroundCount + relayCount
        val renderedStates = mutableListOf<ConnectivityBannerState>()

        /** Mounts explicit foreground/relay callbacks and records every committed banner state. */
        @Composable
        @Suppress("FunctionNaming")
        fun Content() {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                val foregroundEpoch = rememberConnectivityForegroundEpoch()
                ConnectivityEdgeRefreshEffects(
                    effectOwner = connectionState,
                    activeAccountRef = ACCOUNT,
                    runtimeGeneration = RUNTIME_GENERATION,
                    hasValidatedInternet = true,
                    relaysConnected = false,
                    foregroundEpoch = foregroundEpoch,
                    revalidateConnectionReadiness = {
                        error("explicit foreground and relay sources must be used")
                    },
                    revalidateOnForeground = {
                        foregroundCount += 1
                        connectionState.value = connectionState.value.beginReadinessRefresh(presentAttempt = false)
                    },
                    revalidateOnRelaySample = {
                        relayCount += 1
                        connectionState.value = connectionState.value.beginReadinessRefresh(presentAttempt = false)
                    },
                )
                val target =
                    connectivityBannerTarget(
                        hasValidatedInternet = true,
                        activeAccountRef = ACCOUNT,
                        runtimeGeneration = RUNTIME_GENERATION,
                        connectionState = connectionState.value,
                    )
                val displayed =
                    rememberConnectivityBannerPresentation(
                        owner = connectionState,
                        accountRef = ACCOUNT,
                        runtimeGeneration = RUNTIME_GENERATION,
                        target = target,
                    ).displayed
                SideEffect { renderedStates.add(displayed) }
                WhiteNoiseTheme { ChatListInlineConnectivityIndicator(displayed) }
            }
        }
    }

    /** A [LifecycleOwner] test double that starts already resumed, so tests drive STOP/START directly. */
    private class StartedLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry

        init {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        /** Dispatches one lifecycle event to every observer registered on this owner. */
        fun handle(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val OTHER_ACCOUNT = "work"
        const val RUNTIME_GENERATION = 9
        const val MAX_READS_TO_SETTLE = 4
    }
}
