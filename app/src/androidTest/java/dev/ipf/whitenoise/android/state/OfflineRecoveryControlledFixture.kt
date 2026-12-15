package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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

/**
 * Controlled loopback-relay fixture for #5281 device latency qualification.
 * Drives real Marmot native runtimes, [ChatsController], [ConversationController], and
 * [NotificationNetworkRecoveryCoordinator] over an in-process [LoopbackNostrRelay] without touching user data.
 */
internal class OfflineRecoveryControlledFixture(
    private val context: Context,
) : Closeable {
    val relay = LoopbackNostrRelay(advertisedMaxLimit = DEPLOYED_RELAY_LIMIT)
    private val root = File(context.cacheDir, "offline-recovery-controlled-${UUID.randomUUID()}")
    private val runtimes = mutableListOf<Marmot>()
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

    /** Live Android controllers bound to [receiver] for chat-list preview and open-conversation observation. */
    data class ReceiverSurface(
        val appState: WhiteNoiseAppState,
        val chatsController: ChatsController,
        val conversationController: ConversationController,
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
    suspend fun reopenOnline(participant: Participant): Participant {
        val reopened = openRuntime(participant.root)
        return participant.copy(native = reopened)
    }

    /** Mounts isolated [WhiteNoiseAppState], [ChatsController], and [ConversationController] for [receiver]. */
    suspend fun mountReceiverSurface(
        receiver: Participant,
        targetGroupIdHex: String,
    ): ReceiverSurface {
        val prefName = "offline-recovery-${UUID.randomUUID()}"
        preferenceNames += prefName
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accounts = listOf(receiver.account),
                activeAccountRef = receiver.account.label,
                accountIdHexResolver = { receiver.account.accountIdHex },
                initialMarmotRuntime = AppMarmotRuntime(receiver.root.path, receiver.native),
                preferences = context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
            )
        val row = awaitChatRow(receiver, targetGroupIdHex)
        val item = chatListItemFromProjection(row = row, activeAccountIdHex = receiver.account.accountIdHex)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScopes += scope
        val chatsController =
            withContext(Dispatchers.Main.immediate) {
                ChatsController(appState = appState).also {
                    chatControllers += it
                    scope.launch { it.bind(receiver.account.label) }
                }
            }
        val conversationController =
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
        withTimeout(SETUP_TIMEOUT_MILLIS) {
            while (
                withContext(Dispatchers.Main.immediate) {
                    chatsController.items.none { it.id == targetGroupIdHex } || conversationController.isLoading
                }
            ) {
                delay(POLL_MILLIS)
            }
        }
        return ReceiverSurface(appState, chatsController, conversationController)
    }

    /** Detaches active controllers before closing the underlying native runtime. */
    suspend fun unmountReceiverSurface(surface: ReceiverSurface) {
        withContext(Dispatchers.Main.immediate) {
            surface.conversationController.onCleared()
            surface.chatsController.onCleared()
        }
        conversationControllers -= surface.conversationController
        chatControllers -= surface.chatsController
    }

    /** Sends [plaintext] from [sender] in [groupIdHex] and returns the monotonic timestamp after publication. */
    suspend fun sendControlledMessage(
        sender: Participant,
        groupIdHex: String,
        plaintext: String,
    ): Long {
        sender.native.sendText(sender.account.label, groupIdHex, plaintext)
        return SystemClock.elapsedRealtime()
    }

    /** Waits until [relay] observes a new WebSocket connection and [expectedGroupQueries] fresh `#h` queries. */
    suspend fun awaitGroupRelayReconnect(
        connectionsBefore: Int,
        groupQueriesBefore: Int,
        groupTag: String,
        expectedGroupQueries: Int,
    ): Long =
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (
                relay.acceptedConnections.get() <= connectionsBefore ||
                relay.answeredGroupQueries(GROUP_KIND, groupTag) < groupQueriesBefore + expectedGroupQueries
            ) {
                delay(POLL_MILLIS)
            }
            maxOf(relay.lastConnectionAcceptedAtMillis.get(), SystemClock.elapsedRealtime())
        }

    /** Waits until [relay] independently observes at least [expectedNewConnections] new WebSocket connections. */
    suspend fun awaitRelayReconnect(
        connectionsBefore: Int,
        expectedNewConnections: Int = 1,
    ): Long =
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            val targetConnections = connectionsBefore + expectedNewConnections.coerceAtLeast(1)
            while (relay.acceptedConnections.get() < targetConnections) {
                delay(POLL_MILLIS)
            }
            relay.lastConnectionAcceptedAtMillis.get()
        }

    /** Runs the real recovery coordinator against [receiver]'s native `catchUpAccounts()` and asserts honest phases. */
    suspend fun runRealRecoveryCatchUpAndAssertHonestPhases(
        receiver: Participant,
        generation: Long,
    ): NotificationNetworkRecoveryCoordinator {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        bindScopes += scope
        val coordinator =
            NotificationNetworkRecoveryCoordinator(
                scope = scope,
                shouldContinue = { true },
                wakeDurableOutbound = { true },
                ensureNotificationReceiverActive = { true },
                catchUpAccounts = {
                    receiver.native.catchUpAccounts()
                    AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                },
                awaitRetry = { _, _ -> },
                onDrainCompleted = {},
            )
        coordinator.noteNetworkRestored(generation)
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (
                coordinator.performanceSamples().none {
                    it.generation == generation && it.phase == PerformancePhase.ACCOUNT_CATCH_UP_RETURNED
                }
            ) {
                delay(FAST_POLL_MILLIS)
            }
        }
        assertHonestRecoveryPhases(coordinator, generation)
        return coordinator
    }

    /** Waits for [expectedText] across durable storage, chat list, and open conversation on monotonic clocks. */
    @Suppress("LongParameterList")
    suspend fun observeTargetAcrossSurfaces(
        receiver: Participant,
        surface: ReceiverSurface,
        targetGroupIdHex: String,
        expectedText: String,
        initialDurable: List<TargetObservation> = emptyList(),
        initialChatList: List<TargetObservation> = emptyList(),
        initialConversation: List<TargetObservation> = emptyList(),
    ): Triple<List<TargetObservation>, List<TargetObservation>, List<TargetObservation>> {
        val durable = initialDurable.toMutableList()
        val chatList = initialChatList.toMutableList()
        val conversation = initialConversation.toMutableList()
        var durableSeen = false
        var chatListSeen = false
        var conversationSeen = false
        withTimeout(DELIVERY_TIMEOUT_MILLIS) {
            while (!durableSeen || !chatListSeen || !conversationSeen) {
                val now = SystemClock.elapsedRealtime()
                val durableCount = countDurable(receiver, targetGroupIdHex, expectedText)
                durable += TargetObservation(now, matchesTarget = true, count = durableCount)
                if (durableCount == 1) durableSeen = true

                val (previewCount, openCount) =
                    withContext(Dispatchers.Main.immediate) {
                        val preview =
                            surface.chatsController.items
                                .firstOrNull { it.id == targetGroupIdHex }
                                ?.let { item ->
                                    if (item.latest?.plaintext == expectedText) 1 else 0
                                } ?: 0
                        val open = surface.conversationController.timeline.count { it.record.plaintext == expectedText }
                        preview to open
                    }
                val uiNow = SystemClock.elapsedRealtime()
                chatList += TargetObservation(uiNow, matchesTarget = true, count = previewCount)
                conversation += TargetObservation(uiNow, matchesTarget = true, count = openCount)
                if (previewCount == 1) chatListSeen = true
                if (openCount == 1) conversationSeen = true
                if (!durableSeen || !chatListSeen || !conversationSeen) delay(FAST_POLL_MILLIS)
            }
        }
        return Triple(durable, chatList, conversation)
    }

    /** Waits until [controlText] reaches durable storage in [controlGroupIdHex]. */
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

    private suspend fun createParticipant(name: String): Participant {
        val dir = File(root, name)
        val native = openRuntime(dir)
        val relays = listOf(relay.url)
        return Participant(dir, native, native.createIdentity(relays, relays))
    }

    private suspend fun openRuntime(dir: File): Marmot {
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
        native.start()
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

    companion object {
        const val TAG = "OfflineRecoveryFixture"
        const val GROUP_KIND = 445
        const val DEPLOYED_RELAY_LIMIT = 500
        const val HEALTHY_CEILING_MILLIS = 5_000L
        const val HOLD_WAIT_MILLIS = 1_200L
        private const val PAGE_LIMIT = 100u
        private const val POLL_MILLIS = 100L
        private const val FAST_POLL_MILLIS = 50L
        private const val DELETE_ATTEMPTS = 50
        private const val SETUP_TIMEOUT_MILLIS = 40_000L
        private const val DELIVERY_TIMEOUT_MILLIS = 30_000L
    }
}
