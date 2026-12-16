package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.ui.GroupSyncStatusHost
import dev.ipf.whitenoise.android.ui.chats.ChatListInlineConnectivityIndicator
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.chats.rememberChatListConnectivityState
import dev.ipf.whitenoise.android.ui.conversation.TimelineRowMessageBubble
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.Closeable
import java.io.File
import java.util.UUID

internal typealias MainActivityComposeRule = AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>

/**
 * Controlled loopback-relay fixture for #5281 device latency qualification.
 * Drives real Marmot native runtimes, bootstrapped [WhiteNoiseAppState], [ChatsController],
 * [ConversationController], and rendered Compose UI over an in-process [LoopbackNostrRelay].
 */
internal class OfflineRecoveryControlledFixture(
    private val context: Context,
) : Closeable {
    val relay = LoopbackNostrRelay(advertisedMaxLimit = DEPLOYED_RELAY_LIMIT)
    private val root = File(context.cacheDir, "offline-recovery-controlled-${UUID.randomUUID()}")
    private val runtimes = mutableListOf<Marmot>()
    private val appStates = mutableListOf<WhiteNoiseAppState>()
    private val chatControllers = mutableListOf<ChatsController>()
    private val conversationControllers = mutableListOf<ConversationController>()
    private val bindScopes = mutableListOf<CoroutineScope>()
    private val preferenceNames = mutableListOf<String>()

    /** One generated fixture account with its own isolated native store directory. */
    data class Participant(
        val root: File,
        val native: Marmot,
        val account: AccountSummaryFfi,
    )

    /** Two established chats (target + control) sharing one controlled loopback relay. */
    data class DualChatSetup(
        val sender: Participant,
        var receiver: Participant,
        val targetGroupIdHex: String,
        val controlGroupIdHex: String,
        val targetNostrGroupTag: String,
    )

    /** Live Android controllers and mounted Compose surface bound to [receiver]. */
    data class ReceiverSurface(
        val appState: WhiteNoiseAppState,
        val chatsController: ChatsController,
        val conversationController: ConversationController,
        val composeRule: MainActivityComposeRule,
    )

    /** Creates two generated accounts and two accepted chats (target and control) on [relay]. */
    suspend fun establishDualChats(): DualChatSetup {
        MarmotAndroid.initialize(context)
        check(root.mkdirs()) { "fixture root must be created: $root" }
        val sender = createParticipant("sender")
        val receiver = createParticipant("receiver")
        val members = listOf(receiver.account.accountIdHex)
        val targetGroup =
            sender.native.createGroup(sender.account.label, "Target", members, null).requireCreatedGroupId()
        val controlGroup =
            sender.native.createGroup(sender.account.label, "Control", members, null).requireCreatedGroupId()
        awaitAndAcceptInvite(receiver, targetGroup)
        awaitAndAcceptInvite(receiver, controlGroup)
        val targetTag = seedGroupAndReadTag(sender, receiver, targetGroup, "seed-target")
        seedGroupAndReadTag(sender, receiver, controlGroup, "seed-control")
        return DualChatSetup(sender, receiver, targetGroup, controlGroup, targetTag)
    }

    /** Closes [participant]'s native runtime so it misses messages published while offline. */
    suspend fun takeOffline(participant: Participant) {
        runtimes -= participant.native
        participant.native.shutdownAndClose()
    }

    /** Reopens [participant]'s native runtime on the same store directory and relay. */
    suspend fun reopenOnline(
        participant: Participant,
        start: Boolean = false,
    ): Participant = participant.copy(native = openRuntime(participant.root, start = start))

    /** Mounts isolated [WhiteNoiseAppState], live controllers, and real Compose UI for [receiver]. */
    suspend fun mountReceiverSurface(
        composeRule: MainActivityComposeRule,
        receiver: Participant,
        targetGroupIdHex: String,
        bootstrapRuntime: Boolean = true,
    ): ReceiverSurface {
        val appState = createReceiverAppState(receiver, bootstrapRuntime)
        val row = awaitChatRow(receiver, targetGroupIdHex)
        val item = chatListItemFromProjection(row = row, activeAccountIdHex = receiver.account.accountIdHex)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScopes += scope
        val chatsController = bindChatsController(appState, receiver.account.label, scope)
        val conversationController = createConversationController(appState, item, row)
        mountComposeSurface(composeRule, appState, chatsController, conversationController, targetGroupIdHex)
        awaitSurfaceReady(composeRule, chatsController, conversationController, targetGroupIdHex)
        return ReceiverSurface(appState, chatsController, conversationController, composeRule)
    }

    /** Sends [plaintext] from [sender] in [groupIdHex] and returns the monotonic timestamp before send starts. */
    suspend fun sendControlledMessage(
        sender: Participant,
        groupIdHex: String,
        plaintext: String,
    ): Long {
        val sentAt = SystemClock.elapsedRealtime()
        sender.native.sendText(sender.account.label, groupIdHex, plaintext)
        return sentAt
    }

    /** Collected target observations across durable storage, rendered `ChatRow`, and `TimelineRowMessageBubble`. */
    data class TargetSurfaceObservations(
        val durable: List<TargetObservation>,
        val chatList: List<TargetObservation>,
        val conversation: List<TargetObservation>,
    )

    /** Waits for a new connection and [expectedGroupQueries] `#h` queries attributed to [accountIdHex]. */
    suspend fun awaitReceiverGroupRelayReconnect(
        accountIdHex: String,
        connectionsBefore: Int,
        groupQueriesBefore: Int,
        groupTag: String,
        expectedGroupQueries: Int = 1,
    ): Long =
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (
                relay.acceptedConnectionsFor(accountIdHex) <= connectionsBefore ||
                relay.answeredGroupQueriesFor(accountIdHex, GROUP_KIND, groupTag) <
                groupQueriesBefore + expectedGroupQueries
            ) {
                delay(POLL_MILLIS)
            }
            maxOf(relay.lastConnectionAcceptedAtMillisFor(accountIdHex), SystemClock.elapsedRealtime())
        }

    /** Waits until [relay] observes at least [expectedNewConnections] new connections for [accountIdHex]. */
    suspend fun awaitReceiverRelayReconnect(
        accountIdHex: String,
        connectionsBefore: Int,
        expectedNewConnections: Int = 1,
    ): Long =
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            val targetConnections = connectionsBefore + expectedNewConnections.coerceAtLeast(1)
            while (relay.acceptedConnectionsFor(accountIdHex) < targetConnections) {
                delay(POLL_MILLIS)
            }
            relay.lastConnectionAcceptedAtMillisFor(accountIdHex)
        }

    /** Runs [block] while new relay handshakes are parked, releasing them if setup fails. */
    suspend fun <T> withConnectionsHeld(block: suspend (LoopbackNostrRelay.ConnectionHold) -> T): T {
        val hold = LoopbackNostrRelay.ConnectionHold()
        relay.connectionHold = hold
        return try {
            block(hold)
        } catch (error: Throwable) {
            relay.connectionHold = null
            hold.close()
            throw error
        }
    }

    /** Releases a held relay connection gate so parked handshakes complete immediately. */
    fun releaseConnectionHold(hold: LoopbackNostrRelay.ConnectionHold) {
        if (relay.connectionHold === hold) relay.connectionHold = null
        hold.close()
        check(!hold.hadTimeout) { "ConnectionHold timed out before release" }
    }

    /** Waits until the production banner records [phase] on [surface]'s recovery diagnostics. */
    suspend fun awaitBannerPhase(
        surface: ReceiverSurface,
        phase: PerformancePhase,
    ) {
        val diagnostics = surface.appState.recoveryDiagnostics
        val observed =
            kotlinx.coroutines.withTimeoutOrNull(DELIVERY_TIMEOUT_MILLIS) {
                while (diagnostics.bannerTimingSamples().none { it.phase == phase }) {
                    delay(FAST_POLL_MILLIS)
                }
                true
            }
        assertTrue(
            "Timed out waiting for banner phase ${phase.wireName}; " +
                "samples=${diagnostics.bannerTimingSamples()}, " +
                "signals=${surface.appState.connectivitySignals.value}, " +
                "connectionState=${surface.chatsController.connectionState}",
            observed == true,
        )
    }

    /** Real recovery generation and monotonic edge timestamp captured immediately before network restore. */
    data class RestoredRecoveryCycle(
        val generation: Long,
        val settledAtMillis: Long,
    )

    /**
     * Drives a real usable-internet restore through [surface]'s [AppNetworkConnectivity], waits for the
     * production [NotificationNetworkRecoveryCoordinator] to emit [PerformancePhase.ACCOUNT_CATCH_UP_RETURNED],
     * asserts honest phases, and returns the real observed recovery generation plus settled-route timestamp.
     */
    suspend fun triggerNetworkRestoreAndAwaitHonestCatchUp(
        surface: ReceiverSurface,
        baselineGeneration: Long,
        routeHandle: Long = DEFAULT_ROUTE_HANDLE,
        onEdgeRecorded: () -> Unit = {},
    ): RestoredRecoveryCycle {
        val connectivity = surface.appState.network
        val settledAtMillis = SystemClock.elapsedRealtime()
        onEdgeRecorded()
        connectivity.validatedInternetNetworks.update(routeHandle, available = true)
        connectivity.noteActiveNetworkSnapshot(isOnline = true, identityChanged = true)
        val observedGeneration =
            kotlinx.coroutines.withTimeoutOrNull(DELIVERY_TIMEOUT_MILLIS) {
                while (true) {
                    val sample =
                        surface.appState.recoveryDiagnostics
                            .performanceSamples()
                            .firstOrNull {
                                it.generation > baselineGeneration &&
                                    it.phase == PerformancePhase.ACCOUNT_CATCH_UP_RETURNED
                            }
                    if (sample != null) return@withTimeoutOrNull sample.generation
                    delay(FAST_POLL_MILLIS)
                }
                error("Unreachable")
            } ?: throw AssertionError(
                "Timed out waiting for ACCOUNT_CATCH_UP_RETURNED after baseline=$baselineGeneration; " +
                    "samples=${surface.appState.recoveryDiagnostics.performanceSamples()}, " +
                    "signals=${surface.appState.connectivitySignals.value}",
            )
        assertHonestRecoveryPhases(surface.appState.recoveryDiagnostics, observedGeneration)
        return RestoredRecoveryCycle(observedGeneration, settledAtMillis)
    }

    /** Waits for the production Compose banner to show Connected and return to Hidden after [settledAt]. */
    suspend fun awaitProductionBannerCycle(
        surface: ReceiverSurface,
        settledAt: Long,
    ): BannerRecoveryTiming =
        kotlinx.coroutines.withTimeoutOrNull(BANNER_CYCLE_TIMEOUT_MILLIS) {
            while (true) {
                surface.composeRule.waitForIdle()
                val outcome =
                    evaluateBannerRecoveryTiming(
                        settledRouteAtMillis = settledAt,
                        samples = surface.appState.recoveryDiagnostics.bannerTimingSamples(),
                    )
                if (outcome is BannerRecoveryTimingOutcome.Invalid) {
                    throw AssertionError("Invalid production banner timing: ${outcome.reason}")
                }
                val timing = (outcome as BannerRecoveryTimingOutcome.Valid).timing
                if (timing.connectedAtMillis != null && timing.hiddenAfterConnectedAtMillis != null) {
                    return@withTimeoutOrNull timing
                }
                delay(FAST_POLL_MILLIS)
                surface.composeRule.mainClock.advanceTimeBy(FAST_POLL_MILLIS)
            }
            error("Unreachable")
        } ?: throw AssertionError(
            "Timed out waiting for Connected->Hidden banner cycle after settledAt=$settledAt; " +
                "samples=${surface.appState.recoveryDiagnostics.bannerTimingSamples()}, " +
                "signals=${surface.appState.connectivitySignals.value}, " +
                "phase=${surface.appState.phase}, " +
                "groupSync=${surface.appState.runtimeMirrors.groupSync.factsFor(surface.appState.activeAccountRef)}, " +
                "pendingRecovery=${surface.chatsController.connectionOwner.pendingRecovery}, " +
                "connectionState=${surface.chatsController.connectionState}",
        )

    /** Verifies [expectedText] is absent from durable storage and both production Compose surfaces. */
    fun assertTargetAbsent(
        receiver: Participant,
        surface: ReceiverSurface,
        targetGroupIdHex: String,
        expectedText: String,
    ): TargetSurfaceObservations {
        val durableCount = countDurable(receiver, targetGroupIdHex, expectedText)
        val durableNow = SystemClock.elapsedRealtime()
        val previewCount = countRenderedSurface(surface, CHAT_LIST_PREVIEW_TAG, expectedText)
        val chatListNow = SystemClock.elapsedRealtime()
        val openCount = countRenderedSurface(surface, OPEN_CONVERSATION_ROW_TAG, expectedText)
        val conversationNow = SystemClock.elapsedRealtime()
        assertEquals("Target must be absent from durable storage before boundary: $expectedText", 0, durableCount)
        assertEquals("Target must be absent from rendered ChatRow before boundary: $expectedText", 0, previewCount)
        assertEquals(
            "Target must be absent from rendered TimelineRowMessageBubble before boundary: $expectedText",
            0,
            openCount,
        )
        return TargetSurfaceObservations(
            durable = listOf(TargetObservation(durableNow, matchesTarget = true, count = durableCount)),
            chatList = listOf(TargetObservation(chatListNow, matchesTarget = true, count = previewCount)),
            conversation = listOf(TargetObservation(conversationNow, matchesTarget = true, count = openCount)),
        )
    }

    /** Starts collecting target arrival concurrently from the exact restore, send, or release boundary. */
    @Suppress("LongParameterList")
    fun startObservingTarget(
        scope: CoroutineScope,
        receiver: Participant,
        surface: ReceiverSurface,
        targetGroupIdHex: String,
        expectedText: String,
        initial: TargetSurfaceObservations = TargetSurfaceObservations(emptyList(), emptyList(), emptyList()),
    ): Deferred<TargetSurfaceObservations> =
        scope.async(Dispatchers.Default) {
            observeTargetAcrossSurfaces(
                receiver = receiver,
                surface = surface,
                targetGroupIdHex = targetGroupIdHex,
                expectedText = expectedText,
                initialDurable = initial.durable,
                initialChatList = initial.chatList,
                initialConversation = initial.conversation,
            )
        }

    /** Evaluates collected [observations] against causal provenance and the five-second ceiling. */
    fun assertTargetOutcome(
        label: String,
        origin: ReconnectTargetOrigin,
        provenance: ReconnectCycleProvenance,
        observations: TargetSurfaceObservations,
    ): ReconnectTargetLatency {
        val outcome =
            evaluateReconnectTarget(
                ReconnectTargetMeasurement(
                    origin = origin,
                    provenance = provenance,
                    durableObservations = observations.durable,
                    chatListObservations = observations.chatList,
                    conversationObservations = observations.conversation,
                    ceilingMillis = HEALTHY_CEILING_MILLIS,
                ),
            )
        assertTrue("$label failed: $outcome", outcome is ReconnectTargetOutcome.Completed)
        return (outcome as ReconnectTargetOutcome.Completed).latency
    }

    /**
     * Waits for [expectedText] across durable storage and real committed Compose UI (`ChatRow` preview and
     * `TimelineRowMessageBubble` open conversation), timestamping each observation after its read completes.
     */
    @Suppress("LongParameterList")
    suspend fun observeTargetAcrossSurfaces(
        receiver: Participant,
        surface: ReceiverSurface,
        targetGroupIdHex: String,
        expectedText: String,
        initialDurable: List<TargetObservation> = emptyList(),
        initialChatList: List<TargetObservation> = emptyList(),
        initialConversation: List<TargetObservation> = emptyList(),
    ): TargetSurfaceObservations {
        val durable = initialDurable.toMutableList()
        val chatList = initialChatList.toMutableList()
        val conversation = initialConversation.toMutableList()
        var durableSeen = false
        var chatListSeen = false
        var conversationSeen = false
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (!durableSeen || !chatListSeen || !conversationSeen) {
                val durableCount = countDurable(receiver, targetGroupIdHex, expectedText)
                val durableNow = SystemClock.elapsedRealtime()
                durable += TargetObservation(durableNow, matchesTarget = true, count = durableCount)
                if (durableCount == 1) durableSeen = true

                val previewCount = countRenderedSurface(surface, CHAT_LIST_PREVIEW_TAG, expectedText)
                val chatListNow = SystemClock.elapsedRealtime()
                val openCount = countRenderedSurface(surface, OPEN_CONVERSATION_ROW_TAG, expectedText)
                val conversationNow = SystemClock.elapsedRealtime()
                chatList += TargetObservation(chatListNow, matchesTarget = true, count = previewCount)
                conversation += TargetObservation(conversationNow, matchesTarget = true, count = openCount)
                if (previewCount == 1) chatListSeen = true
                if (openCount == 1) conversationSeen = true
                if (!durableSeen || !chatListSeen || !conversationSeen) delay(FAST_POLL_MILLIS)
            }
        }
        return TargetSurfaceObservations(durable, chatList, conversation)
    }

    /** Counts rendered nodes matching [expectedText] inside the production surface [containerTag]. */
    private fun countRenderedSurface(
        surface: ReceiverSurface,
        containerTag: String,
        expectedText: String,
    ): Int =
        surface.composeRule
            .onAllNodes(hasAnyAncestor(hasTestTag(containerTag)) and hasText(expectedText, substring = true))
            .fetchSemanticsNodes()
            .size

    /** Waits until [expectedText] reaches durable storage in [groupIdHex]. */
    suspend fun awaitDurableInGroup(
        receiver: Participant,
        groupIdHex: String,
        expectedText: String,
    ) {
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (countDurable(receiver, groupIdHex, expectedText) == 0) {
                delay(FAST_POLL_MILLIS)
            }
        }
    }

    /** Counts durable rows matching [expectedText] in [groupIdHex]. */
    fun countDurable(
        receiver: Participant,
        groupIdHex: String,
        expectedText: String,
    ): Int =
        receiver.native
            .timelineMessages(
                receiver.account.label,
                TimelineMessageQueryFfi.page(groupIdHex, null, null, null, null, null, PAGE_LIMIT),
            ).messages
            .count { it.plaintext == expectedText }

    /** Asserts that best-effort catch-up never fabricated unobserved native phases. */
    fun assertHonestRecoveryPhases(
        diagnostics: NotificationNetworkRecoveryCoordinator,
        generation: Long,
    ) {
        val phases =
            diagnostics
                .performanceSamples()
                .filter { it.generation == generation }
                .map { it.phase }
                .toSet()
        assertTrue(
            "Expected ACCOUNT_CATCH_UP_RETURNED for generation $generation, saw $phases",
            PerformancePhase.ACCOUNT_CATCH_UP_RETURNED in phases,
        )
        assertFalse(PerformancePhase.ACCOUNT_SUBSCRIPTION_ACTIVATED in phases)
        assertFalse(PerformancePhase.CURRENT_REPLAY_COMPLETE in phases)
        assertFalse(PerformancePhase.DURABLE_INGEST_READY in phases)
        assertEquals(
            PhaseIntervalOutcome.Unknown,
            observedPhaseIntervalMillis(
                samples = diagnostics.performanceSamples(),
                generation = generation,
                startPhase = PerformancePhase.CURRENT_REPLAY_COMPLETE,
                endPhase = PerformancePhase.TIMELINE_PROJECTION_PUBLISHED,
            ),
        )
    }

    override fun close() {
        kotlinx.coroutines.runBlocking {
            withContext(Dispatchers.Main.immediate) {
                conversationControllers.toList().forEach(ConversationController::onCleared)
                chatControllers.toList().forEach(ChatsController::onCleared)
            }
            appStates.toList().forEach { state ->
                runCatching { state.runtimeListenerTeardownOwner.stopForAccountTeardown() }
                    .onFailure { Log.w(TAG, "listener teardown failed", it) }
            }
            bindScopes.forEach(CoroutineScope::cancel)
            runtimes.toList().forEach { runtime ->
                runCatching { runtime.shutdownAndClose() }.onFailure { Log.w(TAG, "runtime shutdown failed", it) }
            }
            relay.close()
            preferenceNames.forEach { context.deleteSharedPreferences(it) }
            repeat(DELETE_ATTEMPTS) {
                if (!root.exists() || root.deleteRecursively()) return@runBlocking
                delay(POLL_MILLIS)
            }
        }
    }

    private suspend fun createReceiverAppState(
        receiver: Participant,
        bootstrapRuntime: Boolean,
    ): WhiteNoiseAppState {
        val prefName = "offline-recovery-${UUID.randomUUID()}"
        preferenceNames += prefName
        val runtime = AppMarmotRuntime(receiver.root.path, receiver.native)
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accounts = listOf(receiver.account),
                activeAccountRef = receiver.account.label,
                accountIdHexResolver = { receiver.account.accountIdHex },
                marmotRuntimeFactory = { runtime },
                initialMarmotRuntime = if (bootstrapRuntime) null else runtime,
                notificationSubscriber = { SilentNotifications },
                preferences = context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
            ).also { appStates += it }
        if (bootstrapRuntime) {
            appState.network.usableValidatedInternetRecovery.seed(
                hasActiveDefaultNetwork = false,
                hasValidatedPhysicalNetwork = false,
            )
            appState.network.noteUsableValidatedInternetSnapshot()
            appState.bootstrap()
        }
        withContext(Dispatchers.Main.immediate) { appState.setAppInForeground(true) }
        return appState
    }

    private suspend fun bindChatsController(
        appState: WhiteNoiseAppState,
        accountRef: String,
        scope: CoroutineScope,
    ): ChatsController =
        withContext(Dispatchers.Main.immediate) {
            ChatsController(appState = appState).also { controller ->
                chatControllers += controller
                scope.launch { controller.bind(accountRef) }
            }
        }

    private suspend fun createConversationController(
        appState: WhiteNoiseAppState,
        item: ChatListItem,
        row: ChatListRowFfi,
    ): ConversationController =
        withContext(Dispatchers.Main.immediate) {
            ConversationController(
                appState = appState,
                initialGroup = item.group,
                initialChatListRow = row,
                initialInviteConfirmationUnresolved = item.inviteConfirmationUnresolved,
                initialIsDm = item.isDm(),
                startOnConstruction = true,
            ).also { conversationControllers += it }
        }

    private suspend fun mountComposeSurface(
        composeRule: MainActivityComposeRule,
        appState: WhiteNoiseAppState,
        chatsController: ChatsController,
        conversationController: ConversationController,
        targetGroupIdHex: String,
    ) {
        withContext(Dispatchers.Main.immediate) {
            composeRule.activity.setShowWhenLocked(true)
            composeRule.activity.setTurnScreenOn(true)
            composeRule.activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            composeRule.activity.setContent {
                WhiteNoiseTheme(darkTheme = false) {
                    GroupSyncStatusHost(appState)
                    val bannerState = rememberChatListConnectivityState(appState, chatsController)
                    Column {
                        ChatListInlineConnectivityIndicator(bannerState)
                        Box(Modifier.testTag(CHAT_LIST_PREVIEW_TAG)) {
                            chatsController.items
                                .firstOrNull { it.id == targetGroupIdHex }
                                ?.let { targetItem ->
                                    ChatRow(
                                        item = targetItem,
                                        appState = appState,
                                        onClick = {},
                                        onOpenProfile = {},
                                    )
                                }
                        }
                        Box(Modifier.testTag(OPEN_CONVERSATION_ROW_TAG)) {
                            Column {
                                conversationController.timeline.forEach { entry ->
                                    ControlledConversationRow(entry, conversationController, appState)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun awaitSurfaceReady(
        composeRule: MainActivityComposeRule,
        chatsController: ChatsController,
        conversationController: ConversationController,
        targetGroupIdHex: String,
    ) {
        withTimeout(SETUP_TIMEOUT_MILLIS) {
            while (
                withContext(Dispatchers.Main.immediate) {
                    chatsController.items.none { it.id == targetGroupIdHex } || conversationController.isLoading
                }
            ) {
                delay(POLL_MILLIS)
            }
        }
        composeRule.waitForIdle()
    }

    private suspend fun createParticipant(name: String): Participant {
        val dir = File(root, name)
        val native = openRuntime(dir, start = true)
        val relays = listOf(relay.url)
        return Participant(dir, native, native.createIdentity(relays, relays))
    }

    private suspend fun openRuntime(
        dir: File,
        start: Boolean,
    ): Marmot {
        val native =
            Marmot.newWithConfiguration(
                dir.path,
                listOf(relay.url),
                MarmotOptions(
                    relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                    deployment = marmotDeploymentWhiteNoise(),
                ),
            )
        runtimes += native
        if (start) native.start()
        return native
    }

    private suspend fun awaitAndAcceptInvite(
        receiver: Participant,
        groupIdHex: String,
    ) {
        withTimeout(SETUP_TIMEOUT_MILLIS) {
            var row = receiver.native.chatListRow(receiver.account.label, groupIdHex)
            while (row?.pendingConfirmation != true) {
                delay(POLL_MILLIS)
                row = receiver.native.chatListRow(receiver.account.label, groupIdHex)
            }
        }
        receiver.native.acceptGroupInvite(receiver.account.label, groupIdHex)
    }

    private suspend fun awaitChatRow(
        receiver: Participant,
        groupIdHex: String,
    ): ChatListRowFfi =
        withTimeout(SETUP_TIMEOUT_MILLIS) {
            var row = receiver.native.chatListRow(receiver.account.label, groupIdHex)
            while (row == null) {
                delay(POLL_MILLIS)
                row = receiver.native.chatListRow(receiver.account.label, groupIdHex)
            }
            row
        }

    private suspend fun seedGroupAndReadTag(
        sender: Participant,
        receiver: Participant,
        groupIdHex: String,
        seedText: String,
    ): String {
        val beforeIds = relay.recordedEvents(GROUP_KIND).map { it.getString("id") }.toSet()
        sender.native.sendText(sender.account.label, groupIdHex, seedText)
        awaitDurableInGroup(receiver, groupIdHex, seedText)
        val published =
            relay.recordedEvents(GROUP_KIND).first { it.getString("id") !in beforeIds }
        val tags = published.getJSONArray("tags")
        for (index in 0 until tags.length()) {
            val tag = tags.getJSONArray(index)
            if (tag.length() > 1 && tag.getString(0) == "h") return tag.getString(1)
        }
        error("Expected #h group tag on kind-$GROUP_KIND fixture event")
    }

    private object SilentNotifications : AppNotificationSubscription {
        override suspend fun next(): Nothing = awaitCancellation()

        override fun close() = Unit
    }

    companion object {
        const val TAG = "OfflineRecoveryFixture"
        const val GROUP_KIND = 445
        const val DEPLOYED_RELAY_LIMIT = 500
        const val HEALTHY_CEILING_MILLIS = 5_000L
        const val HOLD_WAIT_MILLIS = 1_200L
        const val DEFAULT_ROUTE_HANDLE = 101L
        const val CHAT_LIST_PREVIEW_TAG = "offline-recovery-chat-list-preview"
        const val OPEN_CONVERSATION_ROW_TAG = "offline-recovery-open-conversation-row"
        private const val PAGE_LIMIT = 100u
        private const val POLL_MILLIS = 100L
        private const val FAST_POLL_MILLIS = 50L
        private const val DELETE_ATTEMPTS = 50
        private const val SETUP_TIMEOUT_MILLIS = 40_000L
        private const val DELIVERY_TIMEOUT_MILLIS = 30_000L
        private const val BANNER_CYCLE_TIMEOUT_MILLIS = 45_000L
    }
}

@androidx.compose.runtime.Composable
@Suppress("FunctionNaming")
private fun ControlledConversationRow(
    entry: TimelineMessage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
) {
    TimelineRowMessageBubble(
        messageIdHex = entry.record.messageIdHex,
        item = entry,
        controller = controller,
        appState = appState,
        highlighted = false,
        selectionMode = false,
        textSelectionMode = false,
        onTextSelectionModeChange = {},
        onTextSelectionBoundsChange = {},
        batchSelectable = false,
        selected = false,
        onToggleSelection = {},
        rangeDragActive = false,
        onDragSelectionStart = {},
        onDragSelection = { false },
        onDragSelectionEnd = {},
        onDragSelectionCancel = {},
        quickReactionEmojis = emptyList(),
        recentEmojis = emptyList(),
        onEmojiUsed = {},
        isActionMenuOpen = false,
        onActionMenuOpenChange = {},
        onQuickReactionsSave = {},
        onReplyPreviewClick = {},
        showSenderName = false,
        showSenderAvatar = false,
        collapseLongMessages = false,
        readOnly = false,
        parseMarkdown = { entry.record.contentTokens },
    )
}
