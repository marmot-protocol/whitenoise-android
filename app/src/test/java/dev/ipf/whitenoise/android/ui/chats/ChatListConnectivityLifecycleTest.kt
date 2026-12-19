package dev.ipf.whitenoise.android.ui.chats

import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.state.AccountCatchUpOutcome
import dev.ipf.whitenoise.android.state.AccountCatchUpResult
import dev.ipf.whitenoise.android.state.CHAT_LIST_CATCHING_UP_CAP_MS
import dev.ipf.whitenoise.android.state.ChatListConnectionOwner
import dev.ipf.whitenoise.android.state.ChatListConnectionPhase
import dev.ipf.whitenoise.android.state.ChatListConnectionState
import dev.ipf.whitenoise.android.state.ConnectivitySignals
import dev.ipf.whitenoise.android.state.GroupSyncStatus
import dev.ipf.whitenoise.android.state.MessageRecoveryEvidence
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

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

        // A connected catch-up return proves transport readiness, not message recovery.
        composeRule.runOnUiThread { fixture.owner.observe(fixture.owner.launchCatchUp()) }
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
        assertEquals(2, fixture.catchUpRequests)
        assertEquals(ChatListConnectionPhase.Ready, fixture.owner.state.phase)
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /** A pending reconnect never carries over to another account, and the new account needs its own read. */
    @Test fun accountSwitchDuringCatchingUpNeedsTheNewAccountsOwnRead() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        fixture.reconnect(ACCOUNT, bindEpoch = 1L)
        fixture.assertCatchingUp()

        composeRule.runOnUiThread {
            fixture.accountRef = OTHER_ACCOUNT
            fixture.owner.reset(OTHER_ACCOUNT, bindEpoch = 2L)
        }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Hidden, fixture.renderedStates.last())
        fixture.reconnect(OTHER_ACCOUNT, bindEpoch = 2L)
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /**
     * A recovery change during the reconnect's own read makes that read stale: its idle result cannot flash Connected
     * and clear the reconnect before the read that follows the change reports MDK still catching up.
     */
    @Test fun readInFlightWhenRecoveryChangesCannotSettleTheReconnect() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        fixture.reconnect(ACCOUNT, bindEpoch = 1L)
        // The read running since startup is stale; the next one is the reconnect's own read.
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        val reconnectRead = fixture.takeRead()

        composeRule.runOnUiThread {
            fixture.groupSync.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged("account-id", ACCOUNT))
            reconnectRead.complete(recoveryStatus(catchingUp = false))
        }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = true)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /**
     * A fast same-account reconnect that reaches readiness before the list renders Connecting gets its own read: the
     * previous attempt's read, still in flight, cannot settle it.
     */
    @Test fun fastReconnectDoesNotInheritThePreviousAttemptsRead() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        fixture.reconnect(ACCOUNT, bindEpoch = 1L)
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        val firstAttemptRead = fixture.takeRead()
        val requestsBeforeSecondAttempt = fixture.recoveryReadRequests

        composeRule.runOnUiThread {
            fixture.owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
            fixture.owner.observe(fixture.owner.launchCatchUp())
        }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()
        assertEquals(requestsBeforeSecondAttempt + 1, fixture.recoveryReadRequests)

        composeRule.runOnUiThread { firstAttemptRead.complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        fixture.settleWithFreshRead()
    }

    /** The list leaves composition under Settings; on return it still shows catching up and reads afresh. */
    @Test fun leavingTheListWhileCatchingUpKeepsItAfterReturning() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        fixture.reconnect(ACCOUNT, bindEpoch = 1L)
        fixture.assertCatchingUp()
        val requestsBeforeLeaving = fixture.recoveryReadRequests

        composeRule.runOnUiThread { fixture.listShown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.listShown = true }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()
        assertEquals(requestsBeforeLeaving + 1, fixture.recoveryReadRequests)

        fixture.settleWithFreshRead()
        composeRule.runOnUiThread { fixture.listShown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.listShown = true }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Hidden, fixture.renderedStates.last())
    }

    /**
     * MDK can keep a route catching up for a long time. Each attempt shows catching up for at most the cap, timed by
     * the connection owner so leaving the list and returning does not restart it, and then shows Connected (#4753).
     */
    @Test fun catchingUpGivesWayToConnectedAtTheCap() {
        val fixture = RecoveryFixture()
        composeRule.setContent { fixture.Content() }
        composeRule.runOnUiThread { fixture.owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L) }
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Connecting, fixture.renderedStates.last())
        // The cap starts while the list first renders catching up, somewhere inside this window.
        val earliestStart = SystemClock.uptimeMillis()
        composeRule.runOnUiThread { fixture.owner.observe(fixture.owner.launchCatchUp()) }
        composeRule.waitForIdle()
        val latestStart = SystemClock.uptimeMillis()
        val attempt = fixture.owner.state.evidenceEpoch
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = true)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        idleMainLooperUntil(earliestStart + CHAT_LIST_CATCHING_UP_CAP_MS / 2)
        composeRule.waitForIdle()
        fixture.assertCatchingUp()
        composeRule.runOnUiThread { fixture.listShown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.listShown = true }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        // Checked on the owner before Compose draws more frames, which would move the clock past the deadline.
        idleMainLooperUntil(earliestStart + CHAT_LIST_CATCHING_UP_CAP_MS - 1L)
        assertNull(fixture.owner.catchingUpCapReached)
        idleMainLooperUntil(latestStart + CHAT_LIST_CATCHING_UP_CAP_MS)
        assertEquals(attempt, fixture.owner.catchingUpCapReached)
        composeRule.waitForIdle()
        assertTrue(ConnectivityBannerState.JustConnected in fixture.renderedStates)
        composeRule.mainClock.advanceTimeBy(CONNECTIVITY_BANNER_FLASH_MILLIS + FLASH_MARGIN_MILLIS)
        composeRule.waitForIdle()
        assertEquals(ConnectivityBannerState.Hidden, fixture.renderedStates.last())
        assertNull(fixture.owner.pendingRecovery)
    }

    /**
     * A foreground that starts offline claims its revalidation when the route returns while the list is shown. That
     * claim joins the network edge's attempt, so a later return from Settings starts no new attempt and the reconnect
     * keeps catching up until its first cap deadline.
     */
    @Test fun routeReturningWhileTheListIsShownClaimsTheForegroundRevalidation() {
        val fixture = RecoveryFixture(edgeEffects = true)
        fixture.startOffline()
        composeRule.runOnUiThread { fixture.setNetwork(true) }
        composeRule.waitForIdle()
        val attempt = fixture.owner.state.evidenceEpoch
        assertEquals("the network edge and the foreground claim share one attempt", 1, fixture.catchUpRequests)
        assertEquals(1, fixture.foregroundRevalidations)
        assertEquals(ChatListConnectionPhase.Attempting, fixture.owner.state.phase)

        // The cap starts while the list first renders catching up, somewhere inside this window.
        val earliestStart = SystemClock.uptimeMillis()
        composeRule.runOnUiThread {
            fixture.pendingCatchUps.removeFirst().complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
        }
        composeRule.waitForIdle()
        val latestStart = SystemClock.uptimeMillis()
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = false)) }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.takeRead().complete(recoveryStatus(catchingUp = true)) }
        composeRule.waitForIdle()
        fixture.assertCatchingUp()

        repeat(2) {
            composeRule.runOnUiThread { fixture.listShown = false }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { fixture.listShown = true }
            composeRule.waitForIdle()
            fixture.assertCatchingUp()
        }
        assertEquals("returning to the list is not a resume", 1, fixture.foregroundRevalidations)
        assertEquals("returning to the list keeps the attempt", attempt, fixture.owner.state.evidenceEpoch)
        assertEquals(1, fixture.catchUpRequests)

        idleMainLooperUntil(earliestStart + CHAT_LIST_CATCHING_UP_CAP_MS - 1L)
        assertNull(fixture.owner.catchingUpCapReached)
        idleMainLooperUntil(latestStart + CHAT_LIST_CATCHING_UP_CAP_MS)
        assertEquals("the cap fires at its original deadline", attempt, fixture.owner.catchingUpCapReached)
    }

    /**
     * When the route returns while the list is away, no edge reaches the list, so returning to it is the
     * foreground's only revalidation: it runs once, and a second return does not repeat it.
     */
    @Test fun routeReturningWhileTheListIsAwayRevalidatesOnceOnReturn() {
        val fixture = RecoveryFixture(edgeEffects = true)
        fixture.startOffline()
        composeRule.runOnUiThread { fixture.listShown = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { fixture.setNetwork(true) }
        composeRule.waitForIdle()
        assertEquals(0, fixture.catchUpRequests)

        repeat(2) {
            composeRule.runOnUiThread { fixture.listShown = true }
            composeRule.waitForIdle()
            assertEquals(1, fixture.foregroundRevalidations)
            assertEquals(1, fixture.catchUpRequests)
            assertEquals(ChatListConnectionPhase.Validating, fixture.owner.state.phase)
            composeRule.runOnUiThread { fixture.listShown = false }
            composeRule.waitForIdle()
        }
    }

    /** Runs main-thread work, such as the connection owner's timers, that is due by [uptimeMillis]. */
    private fun idleMainLooperUntil(uptimeMillis: Long) {
        val remaining = uptimeMillis - SystemClock.uptimeMillis()
        if (remaining > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(remaining))
    }

    /** A real readiness owner and recovery status reader behind the production banner presentation. */
    private inner class RecoveryFixture(
        private val edgeEffects: Boolean = false,
    ) {
        var online by mutableStateOf(true)
        private val signals = MutableStateFlow(signalsFor(true))
        var foregroundRevalidations = 0
            private set

        /** With [edgeEffects], each catch-up runs until the test completes it, oldest first. */
        val pendingCatchUps = ArrayDeque<CompletableDeferred<AccountCatchUpResult>>()
        var accountRef by mutableStateOf(ACCOUNT)
        var listShown by mutableStateOf(true)
        var catchUpRequests = 0
        var recoveryReadRequests = 0
            private set

        /** Each running recovery status read, oldest first. */
        private val reads = ArrayDeque<CompletableDeferred<AccountRecoveryStatusFfi>>()
        val renderedStates = mutableListOf<ConnectivityBannerState>()
        val groupSync = GroupSyncStatus(clock = { 0L })
        val owner =
            ChatListConnectionOwner(
                runtimeGeneration = { RUNTIME_GENERATION },
                hasValidatedInternet = { online },
                launchCatchUpRequest = {
                    catchUpRequests += 1
                    if (edgeEffects) {
                        CompletableDeferred<AccountCatchUpResult>().also(pendingCatchUps::addLast)
                    } else {
                        CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                    }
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
                    reads.addLast(read)
                    read.await()
                }
            }
            if (listShown) Banner(account)
        }

        /** The production banner presentation for [account], recording every committed state. */
        @Composable
        @Suppress("FunctionNaming")
        private fun Banner(account: String) {
            if (edgeEffects) EdgeEffects(account)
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
                    connection = owner,
                ).displayed
            SideEffect { renderedStates.add(displayed) }
            WhiteNoiseTheme { ChatListInlineConnectivityIndicator(displayed) }
        }

        /** The production network and foreground edges, wired to [owner] as the chat list wires them. */
        @Composable
        @Suppress("FunctionNaming")
        private fun EdgeEffects(account: String) {
            val signal by signals.collectAsState()
            ActiveNetworkRefreshEffect(owner, account, RUNTIME_GENERATION, signals) { available ->
                if (available) {
                    owner.refresh(presentAttempt = true)
                } else {
                    owner.invalidate(PerformancePhase.CONNECTION_NETWORK_LOST)
                }
            }
            ConnectivityEdgeRefreshEffects(
                effectOwner = owner,
                activeAccountRef = account,
                runtimeGeneration = RUNTIME_GENERATION,
                hasValidatedInternet = signal.hasAppNetwork,
                relaysConnected = signal.relaysConnected,
                foregroundEpoch = rememberConnectivityForegroundEpoch(),
                revalidateConnectionReadiness = { error("explicit sources must be used") },
                revalidateOnForeground = {
                    foregroundRevalidations += 1
                    owner.refresh(presentAttempt = false, source = PerformancePhase.CONNECTION_FOREGROUND)
                },
                revalidateOnRelaySample = { error("relays read connected whenever the route is up") },
            )
        }

        /** Moves the route and the signal the edges read together, as the connectivity owner publishes them. */
        fun setNetwork(available: Boolean) {
            online = available
            signals.value = signalsFor(available)
        }

        /** Mounts the list in a foreground that starts offline, with a session the network loss invalidated. */
        fun startOffline() {
            setNetwork(false)
            composeRule.setContent { Content() }
            composeRule.runOnUiThread {
                owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
                owner.invalidate(PerformancePhase.CONNECTION_NETWORK_LOST)
            }
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Offline, renderedStates.last())
            assertEquals("an offline foreground cannot revalidate", 0, foregroundRevalidations)
        }

        /** Starts a session attempt, lets the list show Connecting, then proves transport with connected catch-up. */
        fun reconnect(
            account: String,
            bindEpoch: Long,
        ) {
            composeRule.runOnUiThread { owner.beginSessionAttempt(account, bindEpoch) }
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Connecting, renderedStates.last())
            composeRule.runOnUiThread { owner.observe(owner.launchCatchUp()) }
            composeRule.waitForIdle()
        }

        /** The oldest recovery status read still waiting for MDK. */
        fun takeRead(): CompletableDeferred<AccountRecoveryStatusFfi> {
            var read: CompletableDeferred<AccountRecoveryStatusFfi>? = null
            composeRule.runOnUiThread { read = reads.removeFirstOrNull() }
            return checkNotNull(read) { "no recovery status read is running" }
        }

        /** The list shows catching up, announces it, and has not claimed a completed reconnect. */
        fun assertCatchingUp() {
            assertEquals(ConnectivityBannerState.CatchingUp, renderedStates.last())
            assertFalse(ConnectivityBannerState.JustConnected in renderedStates)
            val text =
                composeRule
                    .onNodeWithText(context.getString(R.string.connectivity_catching_up), useUnmergedTree = true)
                    .fetchSemanticsNode()
            val announced =
                generateSequence(text) { it.parent }.any {
                    it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
                }
            assertTrue("catching up is announced through a polite live region", announced)
            composeRule.onNodeWithText(context.getString(R.string.connectivity_connected)).assertDoesNotExist()
        }

        /**
         * MDK reports a recovery change and then nothing catching up. Reads that began before the change leave the list
         * catching up; the first read that began after it flashes Connected, which clears after the flash.
         */
        fun settleWithFreshRead() {
            var readsBeforeChange = 0
            composeRule.runOnUiThread {
                readsBeforeChange = reads.size
                groupSync.onRuntimeEvent(MarmotEventFfi.RecoveryStatusChanged("account-id", accountRef))
            }
            composeRule.waitForIdle()
            repeat(readsBeforeChange) {
                composeRule.runOnUiThread { takeRead().complete(recoveryStatus(catchingUp = false)) }
                composeRule.waitForIdle()
                assertCatchingUp()
            }
            composeRule.runOnUiThread { takeRead().complete(recoveryStatus(catchingUp = false)) }
            composeRule.waitForIdle()
            assertTrue(ConnectivityBannerState.JustConnected in renderedStates)
            composeRule.mainClock.advanceTimeBy(CONNECTIVITY_BANNER_FLASH_MILLIS + FLASH_MARGIN_MILLIS)
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Hidden, renderedStates.last())
        }
    }

    private fun signalsFor(available: Boolean) =
        ConnectivitySignals(hasValidatedInternet = available, relaysConnected = available, hasActiveNetwork = available)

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

    /** Local SQLite chat-list streams must never mark network transport ready or clear a relay outage. */
    @Test fun localLiveStreamsCannotMarkTransportReady() {
        val streamSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/ChatsControllerLiveStream.kt")
        assertFalse(
            "local SQLite stream emissions must not call noteLiveUpdate",
            streamSource.contains("noteLiveUpdate"),
        )
        assertFalse(
            "local SQLite stream emissions must not call readyFromLiveUpdate",
            streamSource.contains("readyFromLiveUpdate"),
        )
    }

    /** RelayConnectedFollowUpEffect handles drops, reconnects, and already-connected mounts across recomposition. */
    @Test fun relayConnectedFollowUpReconcilesDropsReconnectsAndFreshMounts() {
        val lifecycleOwner = StartedLifecycleOwner()
        val disconnected =
            ConnectivitySignals(
                hasActiveNetwork = true,
                hasValidatedInternet = true,
                relaysConnected = false,
                relayHealthObserved = true,
                relayTotalCount = 3,
                relayConnectedCount = 0,
            )
        val connected = disconnected.copy(relaysConnected = true, relayConnectedCount = 2)
        val signals = MutableStateFlow(connected)
        var connectedEdges = 0
        var disconnectedEdges = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                RelayConnectedFollowUpEffect(
                    effectOwner = Unit,
                    activeAccountRef = ACCOUNT,
                    runtimeGeneration = RUNTIME_GENERATION,
                    connectivitySignals = signals,
                    onRelaysConnected = { connectedEdges += 1 },
                    onRelaysDisconnected = { disconnectedEdges += 1 },
                )
            }
        }
        composeRule.runOnIdle {
            assertEquals("already-connected mount reconciles immediately", 1, connectedEdges)
            assertEquals(0, disconnectedEdges)
            // Duplicate connected emission with more relays must not re-fire.
            signals.value = connected.copy(relayConnectedCount = 3)
        }
        composeRule.runOnIdle {
            assertEquals(1, connectedEdges)
            signals.value = disconnected
        }
        composeRule.runOnIdle {
            assertEquals(1, disconnectedEdges)
            signals.value = connected
        }
        composeRule.runOnIdle { assertEquals(2, connectedEdges) }
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val OTHER_ACCOUNT = "work"
        const val RUNTIME_GENERATION = 9
        const val FLASH_MARGIN_MILLIS = 100L
    }
}

/**
 * End-to-end invariant-gate coverage wiring real [ChatListConnectionOwner], screen connectivity
 * effects, and [rememberConnectivityBannerPresentation] across relay drops, reconnects, recovery
 * settlement, and composition teardown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class ChatListRelayRecoveryLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Confirmed relay drop keeps Connecting visible without dispatching a zero-relay catch-up;
     * reconnect moves to Catching up, does not trip the 30s cap before Ready, requests recovery
     * status after Ready, and flashes Connected only once recovery settles.
     */
    @Test fun relayDropKeepsConnectingAndReconnectSettlesAfterRecoveryRead() {
        val harness = RelayRecoveryHarness(composeRule)
        try {
            harness.mount()
            assertEquals(ChatListConnectionPhase.Ready, harness.owner.state.phase)
            assertEquals(ConnectivityBannerState.Hidden, harness.displayed)
            assertEquals(1, harness.catchUpLaunches)

            // Relay drop moves to Connecting with zero catch-up dispatched while relays are down.
            harness.setRelaysConnected(false)
            assertEquals(ConnectivityBannerState.Connecting, harness.displayed)
            assertEquals(1, harness.catchUpLaunches)

            // Reconnect immediately enters Catching up and starts one fresh connected catch-up.
            harness.setRelaysConnected(true)
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(2, harness.catchUpLaunches)

            // Advancing past 30s during Updating (before Ready) must NOT trip the post-Ready cap.
            composeRule.mainClock.advanceTimeBy(CHAT_LIST_CATCHING_UP_CAP_MS + 1_000L)
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(0, harness.recoveryReads)

            // Catch-up finishes -> Ready -> recovery read is requested before Connected can flash.
            harness.completeReconnectCatchUp()
            assertEquals(ChatListConnectionPhase.Ready, harness.owner.state.phase)
            assertEquals(ConnectivityBannerState.CatchingUp, harness.displayed)
            assertEquals(1, harness.recoveryReads)

            // Recovery settles -> flashes Connected once, then hides after the flash duration.
            harness.settleRecovery()
            assertEquals(ConnectivityBannerState.JustConnected, harness.displayed)
            composeRule.mainClock.advanceTimeBy(CONNECTIVITY_BANNER_FLASH_MILLIS + 100L)
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Hidden, harness.displayed)
        } finally {
            harness.close()
        }
    }

    /** Leaving and returning during Updating with no prior Offline/Connecting never flashes Connected. */
    @Test fun leavingAndReturningDuringUpdatingWithoutPriorDisconnectClearsToHidden() {
        val pendingCatchUp = CompletableDeferred<AccountCatchUpResult>()
        val owner =
            ChatListConnectionOwner(
                runtimeGeneration = { RUNTIME_GENERATION },
                hasValidatedInternet = { true },
                launchCatchUpRequest = { pendingCatchUp },
                hasCurrentSubscriptions = { true },
                hasConnectedRelays = { true },
            )
        owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
        owner.observe(owner.launchCatchUp())
        var mounted by mutableStateOf(true)
        var recoverySettled by mutableStateOf(false)
        var displayed = ConnectivityBannerState.Hidden
        try {
            composeRule.setContent {
                if (mounted) {
                    val target = connectivityBannerTarget(CONNECTED_SIGNALS, ACCOUNT, RUNTIME_GENERATION, owner.state)
                    displayed =
                        rememberConnectivityBannerPresentation(
                            owner = Unit,
                            accountRef = ACCOUNT,
                            runtimeGeneration = RUNTIME_GENERATION,
                            target = target,
                            recoveryEvidence = { floor ->
                                if (floor != null && recoverySettled) {
                                    MessageRecoveryEvidence.Settled
                                } else {
                                    MessageRecoveryEvidence.Unknown
                                }
                            },
                            requestRecoveryRead = { 1L },
                            connection = owner,
                        ).displayed
                }
            }
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.CatchingUp, displayed)
            mounted = false
            composeRule.waitForIdle()
            mounted = true
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.CatchingUp, displayed)
            pendingCatchUp.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
            recoverySettled = true
            composeRule.waitForIdle()
            assertEquals(ConnectivityBannerState.Hidden, displayed)
        } finally {
            owner.clear()
        }
    }

    private class RelayRecoveryHarness(
        private val composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    ) {
        private val signals = MutableStateFlow(CONNECTED_SIGNALS)
        private val reconnectCatchUp = CompletableDeferred<AccountCatchUpResult>()
        private val lifecycleOwner = SimpleStartedLifecycleOwner()
        private var recoverySettled by mutableStateOf(false)
        var catchUpLaunches = 0
        var recoveryReads = 0
        var displayed = ConnectivityBannerState.Hidden
        val owner =
            ChatListConnectionOwner(
                runtimeGeneration = { RUNTIME_GENERATION },
                hasValidatedInternet = { !signals.value.hasConfirmedNoInternet },
                launchCatchUpRequest = {
                    catchUpLaunches += 1
                    CompletableDeferred(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                },
                launchFreshCatchUpRequest = {
                    catchUpLaunches += 1
                    reconnectCatchUp
                },
                hasCurrentSubscriptions = { true },
                hasConnectedRelays = { signals.value.relaysConfirmedConnected },
            )

        /** Starts in Ready and mounts the real banner presentation alongside RelayConnectedFollowUpEffect. */
        fun mount() {
            owner.beginSessionAttempt(ACCOUNT, bindEpoch = 1L)
            owner.observe(owner.launchCatchUp())
            composeRule.mainClock.autoAdvance = false
            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    val liveSignals by signals.collectAsState()
                    val target = connectivityBannerTarget(liveSignals, ACCOUNT, RUNTIME_GENERATION, owner.state)
                    displayed =
                        rememberConnectivityBannerPresentation(
                            owner = Unit,
                            accountRef = ACCOUNT,
                            runtimeGeneration = RUNTIME_GENERATION,
                            target = target,
                            recoveryEvidence = { floor ->
                                if (floor != null && recoverySettled) {
                                    MessageRecoveryEvidence.Settled
                                } else {
                                    MessageRecoveryEvidence.Unknown
                                }
                            },
                            requestRecoveryRead = { (++recoveryReads).toLong() },
                            connection = owner,
                        ).displayed
                    RelayConnectedFollowUpEffect(
                        effectOwner = Unit,
                        activeAccountRef = ACCOUNT,
                        runtimeGeneration = RUNTIME_GENERATION,
                        connectivitySignals = signals,
                        onRelaysConnected = owner::onRelaysConnected,
                        onRelaysDisconnected = owner::onRelaysDisconnected,
                    )
                }
            }
            composeRule.waitForIdle()
        }

        /** Publishes a confirmed connected or disconnected relay sample and settles composition. */
        fun setRelaysConnected(connected: Boolean) {
            composeRule.runOnUiThread {
                signals.value = if (connected) CONNECTED_SIGNALS else DISCONNECTED_SIGNALS
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }

        /** Completes the post-reconnect connected catch-up and settles composition. */
        fun completeReconnectCatchUp() {
            composeRule.runOnUiThread {
                reconnectCatchUp.complete(AccountCatchUpResult(AccountCatchUpOutcome.Succeeded))
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }

        /** Marks MDK recovery settled and advances composition. */
        fun settleRecovery() {
            composeRule.runOnUiThread {
                recoverySettled = true
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }

        /** Tears down the connection owner scope. */
        fun close() = owner.clear()
    }

    private class SimpleStartedLifecycleOwner : LifecycleOwner {
        private val registry =
            LifecycleRegistry(this).apply {
                handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                handleLifecycleEvent(Lifecycle.Event.ON_START)
                handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }

        override val lifecycle: Lifecycle get() = registry
    }

    private companion object {
        const val ACCOUNT = "personal"
        const val RUNTIME_GENERATION = 9
        val DISCONNECTED_SIGNALS =
            ConnectivitySignals(
                hasActiveNetwork = true,
                hasValidatedInternet = true,
                relaysConnected = false,
                relayHealthObserved = true,
                relayTotalCount = 3,
                relayConnectedCount = 0,
            )
        val CONNECTED_SIGNALS = DISCONNECTED_SIGNALS.copy(relaysConnected = true, relayConnectedCount = 2)
    }
}
