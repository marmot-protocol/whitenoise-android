package dev.ipf.whitenoise.android.state

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.runShellCommand
import dev.ipf.whitenoise.android.waitUntil
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in 20-cycle real-device acceptance scenario for issue #2395.
 *
 * A local-relay harness supplies 20 unique plaintexts through the
 * `offlineRecoveryMessages` instrumentation argument. On each `publish_now`
 * status event it publishes the matching message while this device is
 * offline. The device must begin in that conversation, with cellular disabled
 * when Wi-Fi is not its only validated transport. The test verifies the exact
 * text once in durable history and Compose, exercises foreground, background,
 * and repeated-flap recovery, and reports numeric phase percentiles.
 *
 * Each cycle's five-second ceiling runs from its final validated reconnect to
 * the moment exactly one controlled row is visible (#3723). Generic
 * first-frame markers are reported separately and cannot complete a cycle.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class OfflineRecoveryLatencyDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val targetContext = instrumentation.targetContext
    private val connectivity = targetContext.getSystemService(ConnectivityManager::class.java)

    /** Runs the externally coordinated relay scenario and enforces every latency ceiling. */
    @Test
    fun twentyOfflineRecoveryCyclesReachDurableAndVisibleStateExactlyOnce() {
        val messages = requiredMessages()
        val accountRef = requiredArgument(ARG_ACCOUNT_REF)
        val groupIdHex = requiredArgument(ARG_GROUP_ID_HEX)
        val application = composeRule.activity.application as WhiteNoiseApplication
        val diagnostics = application.appState.recoveryDiagnostics
        assumeTrue(
            "Local performance diagnostics are unavailable in this variant",
            PerformanceDiagnostics.start().active,
        )
        composeRule.waitForIdle()
        val suiteBaselineGeneration = latestGeneration(diagnostics)
        val messageLatencies = mutableListOf<Long>()

        try {
            messages.forEachIndexed { index, expectedText ->
                messageLatencies +=
                    runManualRecoveryCycle(application, diagnostics, accountRef, groupIdHex, index, expectedText)
            }

            val report =
                offlineRecoveryLatencyReport(
                    diagnostics.performanceSamples().filter { it.generation > suiteBaselineGeneration },
                )
            assertEquals(REQUIRED_CYCLES, report.completedCycles)
            reportFinal(report, phaseLatency(messageLatencies))
        } finally {
            restoreWifi()
            PerformanceDiagnostics.stop()
        }
    }

    /** Runs one externally coordinated offline/online cycle and returns its exact-target latency. */
    @Suppress("LongParameterList")
    private fun runManualRecoveryCycle(
        application: WhiteNoiseApplication,
        diagnostics: NotificationNetworkRecoveryCoordinator,
        accountRef: String,
        groupIdHex: String,
        index: Int,
        expectedText: String,
    ): Long {
        goOffline()
        reportCycle(index, "publish_now", expectedText)
        SystemClock.sleep(argumentLong(ARG_PUBLISH_WAIT_MILLIS, DEFAULT_PUBLISH_WAIT_MILLIS))
        val observations = mutableListOf(observe(expectedText, offline = true))

        val backgroundCycle = index % SCENARIO_COUNT == BACKGROUND_SCENARIO
        if (backgroundCycle) instrumentation.runOnMainSync { composeRule.activity.moveTaskToBack(true) }
        if (index % SCENARIO_COUNT == REPEATED_FLAP_SCENARIO) repeatRapidFlap()
        if (!backgroundCycle) observations += observe(expectedText, offline = true)
        val baseline = latestGeneration(diagnostics)
        val edge =
            OfflineReconnectEdge(
                baseline,
                restoreWifi(
                    whileOffline = { if (!backgroundCycle) observations += observe(expectedText, offline = true) },
                    whileAwaitingEdge = { if (!backgroundCycle) observations += observe(expectedText) },
                ),
            )
        val nativeBefore = runBlocking { application.appState.marmotIo { appPerformanceSnapshot() } }
        if (backgroundCycle) {
            awaitPhaseAfter(diagnostics, edge, PerformancePhase.ACCOUNT_CATCH_UP_RETURNED)
            foregroundApp()
        }
        return verifyManualCycleOutcome(
            application,
            diagnostics,
            accountRef,
            groupIdHex,
            index,
            expectedText,
            edge,
            observations,
            nativeBefore,
        )
    }

    /**
     * Healthy controlled loopback-relay scenario (#5281): preserves the 5-second offline target budget,
     * adds a second target after the relay independently observes reconnect, isolates control-chat traffic,
     * records durable + chat-list + open-conversation visibility, and reads existing MDK timing deltas.
     */
    @Test
    fun controlledHealthyReconnectMeetsFiveSecondOfflineAndPostReconnectBudgets() =
        runBlocking {
            OfflineRecoveryControlledFixture(targetContext).use { fixture ->
                val setup = fixture.establishDualChats()
                val receiverId = setup.receiver.account.accountIdHex
                val connectionsBefore = requireAttributedReceiverConnection(fixture, receiverId)
                fixture.takeOffline(setup.receiver)
                val offlineTarget = "offline-healthy-${SystemClock.elapsedRealtime()}"
                val offlineControl = "control-offline-${SystemClock.elapsedRealtime()}"
                fixture.sendControlledMessage(setup.sender, setup.targetGroupIdHex, offlineTarget)
                fixture.sendControlledMessage(setup.sender, setup.controlGroupIdHex, offlineControl)

                // Park receiver's relay handshakes during setup so startup catch-up cannot recover early.
                val offline = mountHealthyOfflineSurface(fixture, setup, offlineTarget)
                val surface = offline.surface
                val baseline = latestGeneration(surface.appState.recoveryDiagnostics)
                val offlineObserver =
                    fixture.startObservingTarget(
                        this,
                        setup.receiver,
                        surface,
                        setup.targetGroupIdHex,
                        offlineTarget,
                        offline.initialAbsent,
                    )
                val restored =
                    fixture.triggerNetworkRestoreAndAwaitHonestCatchUp(surface, baseline) {
                        fixture.releaseConnectionHold(offline.connectionHold)
                    }
                val settledAt = restored.settledAtMillis
                val provenance = ReconnectCycleProvenance.RecoveryGeneration(restored.generation, baseline)
                val relayReconnectedAt = fixture.awaitReceiverRelayReconnect(receiverId, connectionsBefore)
                fixture.assertTargetOutcome(
                    "Offline healthy target",
                    ReconnectTargetOrigin.OfflineHealthy(settledAt),
                    provenance,
                    offlineObserver.await(),
                )
                fixture.awaitDurableInGroup(setup.receiver, setup.controlGroupIdHex, offlineControl)

                val postTarget = "post-reconnect-healthy-${SystemClock.elapsedRealtime()}"
                val postControl = "control-post-${SystemClock.elapsedRealtime()}"
                val (postSentAt, postObservations) =
                    sendTargetWithControlAndObserve(this, fixture, setup, surface, postTarget, postControl)
                fixture.assertTargetOutcome(
                    "Post-reconnect healthy target",
                    ReconnectTargetOrigin.PostReconnectHealthy(settledAt, relayReconnectedAt, postSentAt),
                    provenance,
                    postObservations,
                )
                val nativeDeltas =
                    nativeReconnectStageDeltas(offline.nativeBefore, setup.receiver.native.appPerformanceSnapshot())
                assertNotNull(
                    "Expected native MDK catch-up or projection delta to be observed",
                    nativeDeltas[NativeReconnectStage.ACCOUNT_CATCH_UP]
                        ?: nativeDeltas[NativeReconnectStage.INBOUND_DELIVERY_PROJECTION],
                )
            }
        }

    /** Reopens the healthy-scenario receiver with handshakes parked and verifies [offlineTarget] stays absent. */
    private suspend fun mountHealthyOfflineSurface(
        fixture: OfflineRecoveryControlledFixture,
        setup: OfflineRecoveryControlledFixture.DualChatSetup,
        offlineTarget: String,
    ): HealthyOfflineSetup =
        fixture.withConnectionsHeld { hold ->
            setup.receiver = fixture.reopenOnline(setup.receiver, start = false)
            val before = setup.receiver.native.appPerformanceSnapshot()
            val mounted = fixture.mountReceiverSurface(composeRule, setup.receiver, setup.targetGroupIdHex)
            val absent = fixture.assertTargetAbsent(setup.receiver, mounted, setup.targetGroupIdHex, offlineTarget)
            HealthyOfflineSetup(mounted, absent, before, hold)
        }

    private data class HealthyOfflineSetup(
        val surface: OfflineRecoveryControlledFixture.ReceiverSurface,
        val initialAbsent: OfflineRecoveryControlledFixture.TargetSurfaceObservations,
        val nativeBefore: dev.ipf.marmotkit.AppPerformanceSnapshotFfi,
        val connectionHold: LoopbackNostrRelay.ConnectionHold,
    )

    /**
     * Held-relay + banner-timing controlled scenario (#5281): holds target-chat delivery while control-chat
     * traffic flows freely, records Connected -> Hidden banner timing separately, sends a second target after
     * the banner hides, and distinguishes relay hold wait from post-release ingest and rendering.
     */
    @Test
    fun controlledReconnectSeparatesHeldRelayWaitFromIngestAndBannerTiming() =
        runBlocking {
            OfflineRecoveryControlledFixture(targetContext).use { fixture ->
                val setup = fixture.establishDualChats()
                val receiverId = setup.receiver.account.accountIdHex
                val connectionsBefore = requireAttributedReceiverConnection(fixture, receiverId)
                fixture.takeOffline(setup.receiver)
                val hold =
                    fixture.relay.GroupDeliveryHold(
                        kind = OfflineRecoveryControlledFixture.GROUP_KIND,
                        groupTag = setup.targetNostrGroupTag,
                    )
                fixture.relay.groupDeliveryHold = hold
                val offlineTarget = "offline-held-${SystemClock.elapsedRealtime()}"
                fixture.sendControlledMessage(setup.sender, setup.targetGroupIdHex, offlineTarget)
                val (surface, connectionHold) = mountHeldOfflineSurface(fixture, setup, offlineTarget)
                val baseline = latestGeneration(surface.appState.recoveryDiagnostics)
                val restored =
                    fixture.triggerNetworkRestoreAndAwaitHonestCatchUp(surface, baseline) {
                        fixture.releaseConnectionHold(connectionHold)
                    }
                val settledAt = restored.settledAtMillis
                assertTrue(fixture.awaitReceiverRelayReconnect(receiverId, connectionsBefore) >= settledAt)

                val bannerTiming = fixture.awaitProductionBannerCycle(surface, settledAt)
                assertControlFlowsWhileTargetHeld(fixture, setup, offlineTarget)
                val postBannerTarget = "post-banner-held-${SystemClock.elapsedRealtime()}"
                val (postBannerSentAt, initialHeld) =
                    sendAndHoldPostBannerTarget(fixture, setup, surface, postBannerTarget)

                hold.close()
                val releasedAt = hold.releasedAtMillis
                val postBannerObserver =
                    fixture.startObservingTarget(
                        this,
                        setup.receiver,
                        surface,
                        setup.targetGroupIdHex,
                        postBannerTarget,
                        initialHeld,
                    )
                fixture.awaitDurableInGroup(setup.receiver, setup.targetGroupIdHex, offlineTarget)
                val origin =
                    ReconnectTargetOrigin.PostBannerHidden(
                        settledAt,
                        requireNotNull(bannerTiming.connectedAtMillis),
                        requireNotNull(bannerTiming.hiddenAfterConnectedAtMillis),
                        postBannerSentAt,
                        releasedAt,
                    )
                val latency =
                    fixture.assertTargetOutcome(
                        "Post-banner held target",
                        origin,
                        ReconnectCycleProvenance.RecoveryGeneration(restored.generation, baseline),
                        postBannerObserver.await(),
                    )
                assertTrue(requireNotNull(latency.relayHoldMillis) >= OfflineRecoveryControlledFixture.HOLD_WAIT_MILLIS)
                assertTrue(bannerTiming.acknowledgedAndHiddenBefore(releasedAt + latency.durableLatencyMillis))
            }
        }

    /** Sends [target] behind an active hold, waits [HOLD_WAIT_MILLIS], and verifies pre-release absence. */
    private suspend fun sendAndHoldPostBannerTarget(
        fixture: OfflineRecoveryControlledFixture,
        setup: OfflineRecoveryControlledFixture.DualChatSetup,
        surface: OfflineRecoveryControlledFixture.ReceiverSurface,
        target: String,
    ): Pair<Long, OfflineRecoveryControlledFixture.TargetSurfaceObservations> {
        val sentAt = fixture.sendControlledMessage(setup.sender, setup.targetGroupIdHex, target)
        delay(OfflineRecoveryControlledFixture.HOLD_WAIT_MILLIS)
        val absent = fixture.assertTargetAbsent(setup.receiver, surface, setup.targetGroupIdHex, target)
        return sentAt to absent
    }

    /** Reopens [setup]'s receiver with handshakes parked and verifies [offlineTarget] stays absent. */
    private suspend fun mountHeldOfflineSurface(
        fixture: OfflineRecoveryControlledFixture,
        setup: OfflineRecoveryControlledFixture.DualChatSetup,
        offlineTarget: String,
    ): Pair<OfflineRecoveryControlledFixture.ReceiverSurface, LoopbackNostrRelay.ConnectionHold> =
        fixture.withConnectionsHeld { hold ->
            setup.receiver = fixture.reopenOnline(setup.receiver, start = false)
            val mounted = fixture.mountReceiverSurface(composeRule, setup.receiver, setup.targetGroupIdHex)
            fixture.awaitBannerPhase(mounted, PerformancePhase.CONNECTION_BANNER_OFFLINE)
            fixture.assertTargetAbsent(setup.receiver, mounted, setup.targetGroupIdHex, offlineTarget)
            mounted to hold
        }

    /** Proves control-chat traffic flows freely while [heldTarget] stays parked behind the relay hold. */
    private suspend fun assertControlFlowsWhileTargetHeld(
        fixture: OfflineRecoveryControlledFixture,
        setup: OfflineRecoveryControlledFixture.DualChatSetup,
        heldTarget: String,
    ) {
        val controlWhileHeld = "control-while-held-${SystemClock.elapsedRealtime()}"
        fixture.sendControlledMessage(setup.sender, setup.controlGroupIdHex, controlWhileHeld)
        fixture.awaitDurableInGroup(setup.receiver, setup.controlGroupIdHex, controlWhileHeld)
        assertEquals(0, fixture.countDurable(setup.receiver, setup.targetGroupIdHex, heldTarget))
    }

    /**
     * Controlled overlapping validated-route handoff (#4947 / #5281): keeps a second validated route active
     * with no pending push, cuts the original relay transport while foregrounded, and measures native reconnect
     * through durable storage, chat-list preview, and open conversation.
     */
    @Test
    fun controlledOverlappingValidatedRouteHandoffRecoversTargetWhileForegrounded() =
        runBlocking {
            OfflineRecoveryControlledFixture(targetContext).use { fixture ->
                val setup = fixture.establishDualChats()
                val receiverId = setup.receiver.account.accountIdHex
                val surface =
                    fixture.mountReceiverSurface(
                        composeRule = composeRule,
                        receiver = setup.receiver,
                        targetGroupIdHex = setup.targetGroupIdHex,
                        bootstrapRuntime = false,
                    )
                val connectivity = surface.appState.network
                // Two validated routes overlap: route 101 (original) and route 202 (replacement), no pending push.
                connectivity.validatedInternetNetworks.update(101L, available = true)
                connectivity.validatedInternetNetworks.update(202L, available = true)
                connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)

                val connectionsBefore = requireAttributedReceiverConnection(fixture, receiverId)
                val groupQueriesBefore =
                    fixture.relay.answeredGroupQueriesFor(
                        accountIdHex = receiverId,
                        kind = OfflineRecoveryControlledFixture.GROUP_KIND,
                        groupTag = setup.targetNostrGroupTag,
                    )
                val cutAt = fixture.relay.disconnectAllClients()
                // Drop original route while replacement stays validated and app stays foregrounded.
                connectivity.validatedInternetNetworks.update(101L, available = false)
                connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
                assertTrue("Replacement route must remain validated", connectivity.hasValidatedInternet())

                val relayReconnectedAt =
                    fixture.awaitReceiverGroupRelayReconnect(
                        accountIdHex = receiverId,
                        connectionsBefore = connectionsBefore,
                        groupQueriesBefore = groupQueriesBefore,
                        groupTag = setup.targetNostrGroupTag,
                    )
                val handoffTarget = "handoff-target-${SystemClock.elapsedRealtime()}"
                val handoffControl = "handoff-control-${SystemClock.elapsedRealtime()}"
                val (sentAt, observations) =
                    sendTargetWithControlAndObserve(this, fixture, setup, surface, handoffTarget, handoffControl)
                fixture.assertTargetOutcome(
                    label = "Overlapping route handoff target",
                    origin = ReconnectTargetOrigin.RouteHandoff(cutAt, relayReconnectedAt, sentAt),
                    provenance =
                        ReconnectCycleProvenance.RouteHandoffReconnect(
                            observedConnections = fixture.relay.acceptedConnectionsFor(receiverId),
                            baselineConnections = connectionsBefore,
                            replacementRouteValidated = connectivity.hasValidatedInternet(),
                        ),
                    observations = observations,
                )
                fixture.awaitDurableInGroup(setup.receiver, setup.controlGroupIdHex, handoffControl)
            }
        }

    /** Verifies [receiverId] already has an attributed relay connection and returns its count. */
    private fun requireAttributedReceiverConnection(
        fixture: OfflineRecoveryControlledFixture,
        receiverId: String,
    ): Int =
        fixture.relay.acceptedConnectionsFor(receiverId).also { count ->
            assertTrue("Receiver must have an attributed relay connection", count >= 1)
        }

    /** Starts target observation before sending [targetText], then sends [controlText] concurrently. */
    @Suppress("LongParameterList")
    private suspend fun sendTargetWithControlAndObserve(
        scope: kotlinx.coroutines.CoroutineScope,
        fixture: OfflineRecoveryControlledFixture,
        setup: OfflineRecoveryControlledFixture.DualChatSetup,
        surface: OfflineRecoveryControlledFixture.ReceiverSurface,
        targetText: String,
        controlText: String,
    ): Pair<Long, OfflineRecoveryControlledFixture.TargetSurfaceObservations> {
        val initial = fixture.assertTargetAbsent(setup.receiver, surface, setup.targetGroupIdHex, targetText)
        val observer =
            fixture.startObservingTarget(scope, setup.receiver, surface, setup.targetGroupIdHex, targetText, initial)
        val sentAt = fixture.sendControlledMessage(setup.sender, setup.targetGroupIdHex, targetText)
        fixture.sendControlledMessage(setup.sender, setup.controlGroupIdHex, controlText)
        return sentAt to observer.await()
    }

    /** Verifies one externally coordinated cycle against durable storage, banner timing, and honest phase budgets. */
    @Suppress("LongParameterList")
    private fun verifyManualCycleOutcome(
        application: WhiteNoiseApplication,
        diagnostics: NotificationNetworkRecoveryCoordinator,
        accountRef: String,
        groupIdHex: String,
        index: Int,
        expectedText: String,
        edge: OfflineReconnectEdge,
        observations: MutableList<ControlledMessageObservation>,
        nativeBefore: dev.ipf.marmotkit.AppPerformanceSnapshotFfi,
    ): Long {
        val latency = awaitControlledMessage(expectedText, edge, observations)
        composeRule.onAllNodesWithText(expectedText).assertCountEquals(1)
        assertDurableMessageExactlyOnce(application, accountRef, groupIdHex, expectedText)
        val generation = awaitVisibleGenerationAfter(diagnostics, edge)
        val nativeAfter = runBlocking { application.appState.marmotIo { appPerformanceSnapshot() } }
        val nativeDeltas = nativeReconnectStageDeltas(nativeBefore, nativeAfter)
        val bannerOutcome = evaluateBannerRecoveryTiming(edge.atMillis, diagnostics.bannerTimingSamples())
        assertTrue(
            "Invalid banner recovery timing: $bannerOutcome",
            bannerOutcome is BannerRecoveryTimingOutcome.Valid,
        )
        assertGenerationBudgets(diagnostics.performanceSamples(), generation)
        reportCycle(index, "verified", expectedText, generation, latency, nativeDeltas)
        return latency
    }

    /** Requires the harness to provide exactly 20 non-empty, unique messages. */
    private fun requiredMessages(): List<String> {
        val encoded = requiredArgument(ARG_MESSAGES)
        val messages = encoded.split(MESSAGE_SEPARATOR).map(String::trim).filter(String::isNotEmpty)
        assumeTrue("$ARG_MESSAGES must contain exactly $REQUIRED_CYCLES entries", messages.size == REQUIRED_CYCLES)
        assumeTrue("Every recovery message must be unique", messages.distinct().size == messages.size)
        return messages
    }

    /** Reads a required instrumentation argument or skips the opt-in scenario. */
    private fun requiredArgument(name: String): String {
        val value = arguments.getString(name).orEmpty().trim()
        assumeTrue("Missing opt-in instrumentation argument: $name", value.isNotEmpty())
        return value
    }

    /** Disables Wi-Fi and rejects a false offline cycle when another transport remains validated. */
    private fun goOffline() {
        disableWifiAndAwaitOffline(
            "A validated transport remained active; disable cellular before this local-relay scenario",
        )
    }

    /**
     * Enables Wi-Fi, waits until Android validates the restored transport and returns the reconnect edge.
     * The edge is the monotonic time the platform delivered validation to this process, recorded by a
     * network callback independently of polling, so neither the poll interval nor a slow [whileOffline]
     * observation is counted. The callback runs on its own thread, so the stamp does not wait behind the
     * app's connectivity callbacks on the shared ConnectivityThread. A poll can see validation before the
     * callback is delivered, so the edge is never later than the end of that poll. The last poll that found the
     * device offline is the fallback, used only if no callback arrives, and can only overstate latency.
     * [whileOffline] runs on each poll that finds the device offline, and [whileAwaitingEdge] on each poll while
     * the callback is awaited after validation, so a message shown then is observed at its own time.
     */
    private fun restoreWifi(
        whileOffline: () -> Unit = {},
        whileAwaitingEdge: () -> Unit = {},
    ): Long {
        val validatedAt = AtomicLong(0L)
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        validatedAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    }
                }
            }
        var lastOfflineAt = SystemClock.elapsedRealtime()
        var validatedPollAt = 0L
        val callbackThread = HandlerThread("offline-recovery-edge").apply { start() }
        connectivity.registerDefaultNetworkCallback(callback, Handler(callbackThread.looper))
        try {
            instrumentation.runShellCommand("svc wifi enable")
            val validated =
                waitUntil(NETWORK_TRANSITION_TIMEOUT_MILLIS) {
                    val now = SystemClock.elapsedRealtime()
                    hasValidatedInternet().also { online ->
                        if (online) {
                            validatedPollAt = SystemClock.elapsedRealtime()
                        } else {
                            lastOfflineAt = now
                            whileOffline()
                        }
                    }
                }
            assertTrue("Wi-Fi did not regain validated internet", validated)
            // A poll can see validation just before the callback is delivered; give the callback a moment,
            // observing meanwhile so the wait never delays a message that is already visible.
            waitUntil(EDGE_CALLBACK_GRACE_MILLIS) {
                whileAwaitingEdge()
                validatedAt.get() > 0L
            }
        } finally {
            connectivity.unregisterNetworkCallback(callback)
            callbackThread.quitSafely()
        }
        val callbackAt = validatedAt.get()
        return if (callbackAt > 0L) minOf(callbackAt, validatedPollAt) else lastOfflineAt
    }

    /** Exercises a short failed restore before the final validated edge owns recovery. */
    private fun repeatRapidFlap() {
        instrumentation.runShellCommand("svc wifi enable")
        SystemClock.sleep(RAPID_FLAP_MILLIS)
        disableWifiAndAwaitOffline("The rapid flap did not return offline")
    }

    /** Disables Wi-Fi and waits until no validated default transport remains. */
    private fun disableWifiAndAwaitOffline(message: String) {
        instrumentation.runShellCommand("svc wifi disable")
        assertTrue(message, waitUntil(NETWORK_TRANSITION_TIMEOUT_MILLIS) { !hasValidatedInternet() })
    }

    /** Brings the existing task forward without recreating or clearing app state. */
    private fun foregroundApp() {
        val launchIntent =
            checkNotNull(targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        targetContext.startActivity(launchIntent)
        composeRule.waitForIdle()
    }

    /** Returns the newest recovery generation recorded so far. */
    private fun latestGeneration(diagnostics: NotificationNetworkRecoveryCoordinator): Long =
        diagnostics.performanceSamples().maxOfOrNull { it.generation } ?: 0L

    /** Records how many visible rows show the controlled message right now, marking observations made offline. */
    private fun observe(
        expectedText: String,
        offline: Boolean = false,
    ): ControlledMessageObservation {
        val count = composeRule.onAllNodesWithText(expectedText).fetchSemanticsNodes().size
        return ControlledMessageObservation(SystemClock.elapsedRealtime(), count, offline)
    }

    /**
     * Polls the controlled message until exactly one row is visible or the cycle timeout passes,
     * then requires that completion within five seconds of [edge] and returns its latency.
     */
    private fun awaitControlledMessage(
        expectedText: String,
        edge: OfflineReconnectEdge,
        observations: MutableList<ControlledMessageObservation>,
    ): Long {
        // A timeout leaves the observations for the oracle, which names the failure.
        try {
            composeRule.waitUntil(timeoutMillis = cycleTimeoutMillis()) {
                observe(expectedText).also(observations::add).visibleCount != 0
            }
        } catch (_: ComposeTimeoutException) {
        }
        return when (val outcome = controlledMessageOutcome(edge, observations, MESSAGE_CEILING_MILLIS)) {
            is ControlledMessageOutcome.Completed -> outcome.latencyMillis
            is ControlledMessageOutcome.Failed -> throw AssertionError(outcome.reason)
        }
    }

    /** Waits for the visible-frame marker of the generation started by the cycle's final reconnect. */
    private fun awaitVisibleGenerationAfter(
        diagnostics: NotificationNetworkRecoveryCoordinator,
        edge: OfflineReconnectEdge,
    ): Long {
        var generation: Long? = null
        composeRule.waitUntil(timeoutMillis = cycleTimeoutMillis()) {
            generation = recoveryGenerationAfter(diagnostics.performanceSamples(), edge)
            generation != null
        }
        return requireNotNull(generation)
    }

    /** Waits for a recovery phase of the final reconnect before foregrounding a background cycle. */
    private fun awaitPhaseAfter(
        diagnostics: NotificationNetworkRecoveryCoordinator,
        edge: OfflineReconnectEdge,
        phase: PerformancePhase,
    ) {
        assertTrue(
            "Recovery never reached ${phase.wireName}",
            waitUntil(cycleTimeoutMillis()) {
                diagnostics.performanceSamples().any { it.generation > edge.generationBaseline && it.phase == phase }
            },
        )
    }

    /** Confirms that durable history contains one and only one exact target row. */
    private fun assertDurableMessageExactlyOnce(
        application: WhiteNoiseApplication,
        accountRef: String,
        groupIdHex: String,
        expectedText: String,
    ) {
        val exactCount =
            runBlocking {
                application.appState.marmotIo {
                    timelineMessages(
                        accountRef,
                        TimelineMessageQueryFfi.page(
                            groupIdHex = groupIdHex,
                            search = null,
                            before = null,
                            beforeMessageId = null,
                            after = null,
                            afterMessageId = null,
                            limit = DURABLE_QUERY_LIMIT,
                        ),
                    ).messages.count { it.plaintext == expectedText }
                }
            }
        assertEquals("Expected one durable row for the controlled relay message", 1, exactCount)
    }

    /** Reports machine-readable cycle progress without message bodies or identifiers. */
    private fun reportCycle(
        index: Int,
        state: String,
        expectedText: String,
        generation: Long? = null,
        messageLatencyMillis: Long? = null,
        nativeDeltas: Map<NativeReconnectStage, NativeReconnectStageDelta?> = emptyMap(),
    ) {
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putInt("offline_recovery_cycle", index + 1)
                putString("offline_recovery_state", state)
                putInt("offline_recovery_expected_length", expectedText.length)
                generation?.let { putLong("offline_recovery_generation", it) }
                messageLatencyMillis?.let { putLong("offline_recovery_message_latency_ms", it) }
                nativeDeltas.forEach { (stage, delta) ->
                    delta?.let { putLong("${stage.wireName}_duration_ms", it.durationSumMillis) }
                }
            },
        )
    }

    /** Reports device/build context, the controlled-message latency and p50/p95/max for every observed phase. */
    private fun reportFinal(
        report: OfflineRecoveryLatencyReport,
        messageLatency: OfflineRecoveryPhaseLatency,
    ) {
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                putInt("api", Build.VERSION.SDK_INT)
                putString("build_fingerprint", Build.FINGERPRINT)
                putInt("completed_cycles", report.completedCycles)
                putLong("controlled_message_p50_ms", messageLatency.p50Millis)
                putLong("controlled_message_p95_ms", messageLatency.p95Millis)
                putLong("controlled_message_max_ms", messageLatency.maximumMillis)
                report.phaseLatencies.forEach { (phase, latency) ->
                    putLong("${phase.wireName}_p50_ms", latency.p50Millis)
                    putLong("${phase.wireName}_p95_ms", latency.p95Millis)
                    putLong("${phase.wireName}_max_ms", latency.maximumMillis)
                }
            },
        )
    }

    /** Returns whether Android currently exposes a validated default network. */
    private fun hasValidatedInternet(): Boolean {
        val network = connectivity.activeNetwork ?: return false
        return connectivity
            .getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    /** Reads a positive long argument while preserving a bounded default. */
    private fun argumentLong(
        name: String,
        defaultValue: Long,
    ): Long = arguments.getString(name)?.toLongOrNull()?.takeIf { it > 0L } ?: defaultValue

    /** Returns the per-cycle fixture timeout. */
    private fun cycleTimeoutMillis(): Long = argumentLong(ARG_CYCLE_TIMEOUT_MILLIS, DEFAULT_CYCLE_TIMEOUT_MILLIS)

    private companion object {
        const val ARG_MESSAGES = "offlineRecoveryMessages"
        const val ARG_ACCOUNT_REF = "offlineRecoveryAccountRef"
        const val ARG_GROUP_ID_HEX = "offlineRecoveryGroupIdHex"
        const val ARG_PUBLISH_WAIT_MILLIS = "offlineRecoveryPublishWaitMillis"
        const val ARG_CYCLE_TIMEOUT_MILLIS = "offlineRecoveryCycleTimeoutMillis"
        const val MESSAGE_SEPARATOR = "|"
        const val REQUIRED_CYCLES = 20
        const val SCENARIO_COUNT = 4
        const val BACKGROUND_SCENARIO = 1
        const val REPEATED_FLAP_SCENARIO = 2
        const val DEFAULT_PUBLISH_WAIT_MILLIS = 1_000L
        const val DEFAULT_CYCLE_TIMEOUT_MILLIS = 15_000L
        const val NETWORK_TRANSITION_TIMEOUT_MILLIS = 15_000L
        const val RAPID_FLAP_MILLIS = 150L
        const val MESSAGE_CEILING_MILLIS = 5_000L
        const val EDGE_CALLBACK_GRACE_MILLIS = 1_000L
        const val DURABLE_QUERY_LIMIT = 500u
    }
}

/**
 * Enforces only honestly observed recovery phase ceilings for one cycle and rejects inverted intervals.
 * Unobserved native milestones remain unknown rather than fabricated from best-effort catch-up return.
 * Live delivery can legitimately project before best-effort catch-up returns, in which case the causal
 * subscription-to-projection interval owns the 1-second UI projection budget.
 */
private fun assertGenerationBudgets(
    samples: List<NotificationNetworkRecoverySample>,
    generation: Long,
) {
    val cycle = samples.filter { it.generation == generation }
    val catchUpReturn = cycle.phaseElapsed(PerformancePhase.ACCOUNT_CATCH_UP_RETURNED)
    assertTrue("Best-effort catch-up return exceeded 3 seconds: $catchUpReturn ms", catchUpReturn <= 3_000L)
    val timelineProjected = cycle.any { it.phase == PerformancePhase.TIMELINE_PROJECTION_PUBLISHED }
    val projectionPhase =
        if (timelineProjected) {
            PerformancePhase.TIMELINE_PROJECTION_PUBLISHED
        } else {
            PerformancePhase.CHAT_LIST_PROJECTION_PUBLISHED
        }
    val subscriptionPhase =
        if (timelineProjected) {
            PerformancePhase.TIMELINE_SUBSCRIPTION_RECEIVED
        } else {
            PerformancePhase.CHAT_LIST_SUBSCRIPTION_RECEIVED
        }
    val deliveryToProjection =
        observedPhaseIntervalMillis(samples, generation, subscriptionPhase, projectionPhase)
    if (deliveryToProjection is PhaseIntervalOutcome.Invalid) {
        throw AssertionError(deliveryToProjection.reason)
    }
    if (deliveryToProjection is PhaseIntervalOutcome.Measured) {
        assertTrue(
            "Subscription-to-projection exceeded 1 second: ${deliveryToProjection.intervalMillis} ms",
            deliveryToProjection.intervalMillis <= 1_000L,
        )
    }
    when (
        val catchUpToProjection =
            observedPhaseIntervalMillis(
                samples = samples,
                generation = generation,
                startPhase = PerformancePhase.ACCOUNT_CATCH_UP_RETURNED,
                endPhase = projectionPhase,
            )
    ) {
        is PhaseIntervalOutcome.Measured ->
            assertTrue(
                "Post-catch-up projection exceeded 1 second: ${catchUpToProjection.intervalMillis} ms",
                catchUpToProjection.intervalMillis <= 1_000L,
            )
        is PhaseIntervalOutcome.Invalid ->
            assertTrue(
                "Projection preceded catch-up return without valid subscription->projection interval: " +
                    "$catchUpToProjection / $deliveryToProjection",
                deliveryToProjection is PhaseIntervalOutcome.Measured,
            )
        PhaseIntervalOutcome.Unknown -> throw AssertionError("Missing ${projectionPhase.wireName} marker")
    }
}

private fun List<NotificationNetworkRecoverySample>.phaseElapsed(phase: PerformancePhase): Long =
    requireNotNull(firstOrNull { it.phase == phase }?.elapsedMillis) { "Missing ${phase.wireName} marker" }
