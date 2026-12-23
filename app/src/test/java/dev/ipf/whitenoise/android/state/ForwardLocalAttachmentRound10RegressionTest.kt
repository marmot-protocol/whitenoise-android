package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSheetHost
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSnapshotEffect
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchDeleteStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardConfirmGate
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessagePickerFullScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberForwardSheetSubmitCoordinator
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
import dev.ipf.whitenoise.android.ui.share.chatRow
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 10 regressions covering synchronous account-switcher and automatic recipient-pruning cancellation before
 * recomposition, repeated window eviction across in-memory validation shortcuts, stale observer fencing after
 * confirm-time album rejection, and preserving open pickers and persisted recipients across repeated transient
 * refresh failures under the production [BatchForwardSnapshotEffect].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound10RegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    /** Releases controllers and deletes temporary probe disk caches after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.appState.attachChatsController(null)
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
        chatsControllers.forEach(ChatsController::onCleared)
        chatsControllers.clear()
    }

    /** Opening the multi-account switcher cancels suspended verification synchronously before any recomposition. */
    @Test
    fun openingAccountSwitcherDuringSuspendedVerificationCancelsBeforeRecomposition() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a"))
        addSecondaryAccount(conversation)
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a1".repeat(32), "hello")
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val gate = CompletableDeferred<Boolean>()
        composeRule.setContent {
            ForwardMessageSheet(
                appState = conversation.appState,
                payloads = listOf(payload),
                sourceAccountRef = conversation.boundAccountRef,
                originGroupIdHex = conversation.group.groupIdHex,
                onDismiss = {},
                restoredRequest =
                    ForwardTestPendingStore.pendingRequest(
                        "acct-switch-cancel",
                        conversation,
                        listOf(payload),
                        "dest-a",
                    ),
                verifySubmit = {
                    started.set(true)
                    awaitCancelledGate(gate, cancelled)
                },
            )
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { started.get() }

        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG).performClick()
            assertTrue("account switcher click must cancel verification before recomposition", cancelled.get())
            gate.complete(true)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertNull(conversation.appState.forwarding.state.value)
    }

    /**
     * Automatic recipient pruning cancels suspended verification synchronously before `onPickerStateChanged`
     * recomposes.
     */
    @Test
    fun automaticRecipientPruningCancelsSuspendedVerificationBeforeRecomposition() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        val chats = attachDestinationChats(conversation, listOf("dest-a", "dest-b"), isLoading = false)
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a2".repeat(32), "hello")
        val started = AtomicBoolean(false)
        val verifyJobRef = AtomicReference<Job?>(null)
        val cancelledBeforeListener = AtomicBoolean(false)
        val prunedListenerSeen = AtomicBoolean(false)
        val gate = CompletableDeferred<Boolean>()
        mountPruningPicker(
            conversation = conversation,
            payload = payload,
            started = started,
            verifyJobRef = verifyJobRef,
            gate = gate,
            onPruned = { verifying ->
                cancelledBeforeListener.set(verifyJobRef.get()?.isCancelled == true && !verifying)
                gate.complete(true)
                prunedListenerSeen.set(true)
            },
        )
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { started.get() }
        composeRule.runOnIdle {
            val trigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH
            val snapshot = ChatListSubscriptionUpdateFfi.Snapshot(rows = listOf(chatRow("dest-b")), trigger = trigger)
            chats.applyChatListSubscriptionUpdate(requireNotNull(conversation.boundAccountRef), snapshot)
            chats.recompute(scheduleBackgroundEnrichment = false)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { prunedListenerSeen.get() }
        composeRule.waitForIdle()
        assertTrue("automatic recipient pruning must cancel before onPickerStateChanged", cancelledBeforeListener.get())
        assertTrue(verifyJobRef.get()?.isCancelled == true)
        assertNull(conversation.appState.forwarding.state.value)
    }

    /**
     * When off-window B re-enters the timeline during A's lookup (validating from memory) and is evicted again and
     * edited during C's lookup, confirm-time verification still re-validates B in MDK and rejects the stale caption.
     */
    @Test
    fun repeatedWindowEvictionDuringBatchVerificationRevalidatesInMdk() {
        val (idA, idB, idC) = Triple("e1".repeat(32), "e2".repeat(32), "e3".repeat(32))
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e1")
        val refB = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e2")
        val refC = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e3")
        val recordA = ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a")
        val recordB = AtomicReference(ForwardTestPendingStore.mediaRecord(idB, 3uL, refB, "b-before"))
        val recordC = ForwardTestPendingStore.mediaRecord(idC, 4uL, refC, "c")
        val aStarted = AtomicBoolean(false)
        val cStarted = AtomicBoolean(false)
        val bLookups = AtomicInteger(0)
        val releaseA = CountDownLatch(1)
        val releaseC = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA, recordB.get(), recordC),
                onOpenMessageWindow = { id ->
                    when (id) {
                        idA -> awaitLatchThenReturn(aStarted, releaseA, recordA)
                        idB -> recordB.get().also { bLookups.incrementAndGet() }
                        idC -> awaitLatchThenReturn(cStarted, releaseC, recordC)
                        else -> null
                    }
                },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val fullTimeline = conversation.timeline
        val timelineState = mutableStateOf(fullTimeline)
        mountFullBatchHost(conversation, selected, actionStates, timelineState)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(idA, idB, idC))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")

        val evictedAll = fullTimeline.filterNot { it.record.messageIdHex in setOf(idA, idB, idC) }
        setControllerTimeline(conversation, timelineState, evictedAll)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { aStarted.get() }
        setControllerTimeline(conversation, timelineState, fullTimeline.filter { it.record.messageIdHex == idB })
        releaseA.countDown()
        composeRule.waitUntil(timeoutMillis = 5_000) { cStarted.get() }
        setControllerTimeline(conversation, timelineState, emptyList())
        recordB.set(
            ForwardTestPendingStore.mediaRecord(idB, 3uL, refB, "b-edited-after-reentry").copy(
                edit = TimelineEditSummaryFfi(1uL, "edit-$idB", 30uL),
            ),
        )
        releaseC.countDown()

        composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
        assertTrue("B must be authoritatively checked in MDK after second eviction", bLookups.get() >= 1)
        assertNull(conversation.appState.forwarding.state.value)
        assertNull(selected[idB]?.action?.forwardPayload)
        assertNull(store.current)
    }

    /**
     * A periodic observer probe that read both album slots before eviction cannot resurrect the album if it returns
     * after confirm-time verification has already authoritatively rejected slot 1.
     */
    @Test
    fun lateStaleObserverProbeCannotResurrectConfirmRejectedAlbum() {
        val albumId = "e4".repeat(32)
        val ref1 =
            FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                ciphertextSha256 = "e5".repeat(32),
                plaintextSha256 = "e6".repeat(32),
            )
        val albumRecord = ForwardTestPendingStore.albumRecord(albumId, FORWARD_TEST_LOCATORLESS_PHOTO, ref1)
        val probeCalls = AtomicInteger(0)
        val staleProbePaused = AtomicBoolean(false)
        val staleLatchReleased = AtomicBoolean(false)
        val nextRefreshEntered = AtomicBoolean(false)
        val releaseStaleProbe = CountDownLatch(1)
        val blockNextRefresh = CountDownLatch(1)
        val slot1Evicted = AtomicBoolean(false)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(albumRecord)) { targets ->
                when (probeCalls.incrementAndGet()) {
                    2 ->
                        targets.map { localAssetFixture("stale-both", 64uL) }.also {
                            staleProbePaused.set(true)
                            staleLatchReleased.set(releaseStaleProbe.await(5, TimeUnit.SECONDS))
                        }
                    in 4..Int.MAX_VALUE -> {
                        nextRefreshEntered.set(true)
                        blockNextRefresh.await(5, TimeUnit.SECONDS)
                        targets.map { localAssetFixture(null, 0uL) }
                    }
                    else -> liveAlbumAssets(targets, slot1Evicted.get())
                }
            }
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        mountFullBatchHost(conversation, selected, actionStates, mutableStateOf(conversation.timeline), 40L)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(albumId))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { staleProbePaused.get() }
            slot1Evicted.set(true)
            composeRule.onNodeWithTag("forward.confirm").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
            assertNull(selected[albumId]?.action?.forwardPayload)
            assertNull(store.current)
            releaseStaleProbe.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { nextRefreshEntered.get() }
            composeRule.waitForIdle()
            assertTrue("stale probe latch must release before timeout", staleLatchReleased.get())
            val slot1Verdict = actionStates.settledNativeSlots[ForwardLocalAttachmentSlot(albumId, 1)]
            assertTrue("miss must stay authoritative", slot1Verdict?.authoritative == true && !slot1Verdict.available)
            assertNull("stale observer must not restore album payload", selected[albumId]?.action?.forwardPayload)
            assertFalse(canSubmitBatchForward(payloads, conversation, actionStates))
            assertNull(conversation.appState.forwarding.state.value)
        } finally {
            releaseStaleProbe.countDown()
            blockNextRefresh.countDown()
        }
    }

    /** Returns live album assets with slot 1 omitted when [slot1Evicted] is true. */
    private fun liveAlbumAssets(
        targets: List<dev.ipf.marmotkit.AttachmentLocalTargetFfi>,
        slot1Evicted: Boolean,
    ) = targets.map { target ->
        if (slot1Evicted && target.attachmentIndex == 1u) {
            localAssetFixture(null, 0uL)
        } else {
            localAssetFixture("live-${target.attachmentIndex}", 64uL)
        }
    }

    /**
     * Two consecutive exhausted transient refresh failures keep the batch picker open and preserve persisted
     * recipients under the production [BatchForwardSnapshotEffect], block confirmation while indeterminate, and
     * automatically recover when native reads succeed again.
     */
    @Test
    fun twoConsecutiveExhaustedRefreshesPreservePickerAndRecover() {
        val msgId = "e7".repeat(32)
        val record =
            ForwardTestPendingStore.mediaRecord(msgId, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, plaintext = "photo")
        val failProbe = AtomicBoolean(false)
        val failedCalls = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(record)) { targets ->
                if (failProbe.get()) {
                    failedCalls.incrementAndGet()
                    throw IOException("transient keep busy")
                }
                targets.map { localAssetFixture("retained", 128uL) }
            }
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountFullBatchHost(conversation, selected, actionStates, timelineState, freshnessIntervalMs = 40L)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(msgId))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current?.selectedGroupIds == listOf("dest-a") }

        failProbe.set(true)
        val twoExhaustedRefreshes = 2 * (1 + FORWARD_INDETERMINATE_RETRY_LIMIT)
        composeRule.waitUntil(timeoutMillis = 5_000) { failedCalls.get() >= twoExhaustedRefreshes }
        composeRule.mainClock.advanceTimeBy(120L)
        composeRule.waitForIdle()
        assertNotNull("picker must stay open across repeated transient failures", actionStates.forwardSnapshot.value)
        assertNotNull("selection payload must stay intact", selected[msgId]?.action?.forwardPayload)
        assertEquals(listOf("dest-a"), store.current?.selectedGroupIds)
        composeRule.onNodeWithTag("forward.title").assertIsDisplayed()
        assertFalse("confirm must stay disabled while indeterminate", isConfirmEnabled())

        failProbe.set(false)
        awaitConfirmEnabled()
        assertEquals(listOf("dest-a"), store.current?.selectedGroupIds)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { conversation.appState.forwarding.state.value != null }
        val started = requireNotNull(conversation.appState.forwarding.state.value)
        assertEquals(listOf("dest-a"), started.targets.map { it.groupIdHex })
    }

    /** Mounts the production observer, [BatchForwardSnapshotEffect], and [BatchForwardSheetHost] together. */
    private fun mountFullBatchHost(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        timelineState: MutableState<List<TimelineMessage>>,
        freshnessIntervalMs: Long = 60_000L,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val rows = timelineState.value
            val selectable = projectSelectableMessages(rows, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(rows, lazyOf(selectable))
            val uiState =
                rememberConversationBatchSelectionUiState(
                    selectedMessages = selected,
                    chatId = conversation.group.groupIdHex,
                    activeAccountRef = conversation.boundAccountRef,
                    runtimeGeneration = conversation.appState.runtimeGeneration,
                    composerGate = ComposerGate.COMPOSER,
                    restrictLocalActions = false,
                    appState = conversation.appState,
                )
            val deleteStates = remember { ConversationBatchDeleteStates() }
            val batch =
                ConversationBatchSelection(
                    selectionMode = selected.isNotEmpty(),
                    uiState = uiState,
                    selectedMessages = selected,
                    actionStates = actionStates,
                    deleteStates = deleteStates,
                    clipboard = remember { ClipboardCopier(context, {}, {}) },
                    documentSaveFallback = remember { DocumentSaveFallback { _, _, _, _ -> } },
                )
            LaunchedEffect(conversation, rows) {
                observeBatchSelectionCache(
                    controller = conversation,
                    selectedMessages = selected,
                    timeline = index,
                    pendingTimelineRemovedMessageIds = emptySet(),
                    eligibilityNowSeconds = 10uL,
                    mediaCacheRevisionState = revisionState,
                    actionStates = actionStates,
                    freshnessIntervalMs = freshnessIntervalMs,
                )
            }
            BatchForwardSnapshotEffect(batch)
            BatchForwardSheetHost(
                appState = conversation.appState,
                controller = conversation,
                selectedMessages = selected,
                actionStates = actionStates,
                onDismiss = {
                    actionStates.forwardSnapshot.value = null
                    selected.clear()
                },
            )
        }
    }

    /** Selects [messageIds] in [selected] and waits for the observer to populate forward payloads and retention. */
    private fun selectBatchMediaRows(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        messageIds: List<String>,
    ): List<ForwardMessagePayload.Media> {
        val projected = projectSelectableMessages(conversation.timeline, conversation, 10uL)
        val entries = messageIds.map { id -> id to projected.getValue(id) }
        composeRule.runOnIdle {
            entries.forEach { (id, sel) -> selected[id] = sel }
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            messageIds.all { id ->
                actionStates.retainedOffWindowMediaByMessage.containsKey(id) &&
                    selected[id]?.action?.forwardPayload is ForwardMessagePayload.Media
            }
        }
        return messageIds.map { id ->
            requireNotNull(selected[id]?.action?.forwardPayload as? ForwardMessagePayload.Media)
        }
    }

    /** Opens the batch forward picker for [payloads] and selects [destGroupId]. */
    private fun openBatchSnapshotAndSelectDest(
        actionStates: ConversationBatchActionStates,
        payloads: List<ForwardMessagePayload>,
        destGroupId: String,
    ) {
        composeRule.runOnIdle {
            actionStates.forwardSnapshot.value = payloads
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat.row.$destGroupId").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chat.row.$destGroupId").performClick()
        awaitConfirmEnabled()
    }

    /** Replaces both `controller.timeline` and [timelineState] cleanly on the Compose thread. */
    private fun setControllerTimeline(
        conversation: ConversationController,
        timelineState: MutableState<List<TimelineMessage>>,
        updated: List<TimelineMessage>,
    ) {
        composeRule.runOnIdle {
            conversation.timeline = updated
            timelineState.value = updated
            Snapshot.sendApplyNotifications()
        }
    }

    /** Adds a second signed-in signing account so the forward picker enables its multi-account switcher button. */
    private fun addSecondaryAccount(conversation: ConversationController) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("accountInventory")
        field.isAccessible = true
        val inventory = field.get(conversation.appState) as AccountInventory
        inventory.accounts = inventory.accounts + testAccount("acct-secondary", "bb".repeat(32))
    }

    /** Marks [started], awaits [release], and returns [record] for deterministic off-window lookup interleaving. */
    private fun awaitLatchThenReturn(
        started: AtomicBoolean,
        release: CountDownLatch,
        record: TimelineMessageRecordFfi,
    ): TimelineMessageRecordFfi {
        started.set(true)
        assertTrue("lookup gate timed out waiting for test release", release.await(5, TimeUnit.SECONDS))
        return record
    }

    /** Suspends on [gate] and records cancellation if the coroutine cancels before [gate] completes. */
    private suspend fun awaitCancelledGate(
        gate: CompletableDeferred<Boolean>,
        cancelled: AtomicBoolean,
    ): Boolean =
        try {
            gate.await()
        } finally {
            if (!gate.isCompleted) cancelled.set(true)
        }

    /** Attaches a destination [ChatsController] populated with [groupIds]. */
    private fun attachDestinationChats(
        conversation: ConversationController,
        groupIds: List<String>,
        isLoading: Boolean = false,
    ): ChatsController =
        ForwardTestPendingStore.attachDestinationChats(
            conversation = conversation,
            chatsControllers = chatsControllers,
            groupIds = groupIds,
            isLoading = isLoading,
        )

    /** Mounts the real [ForwardConfirmGate] + [ForwardMessagePickerFullScreen] to observe pruning order. */
    @Suppress("LongParameterList")
    private fun mountPruningPicker(
        conversation: ConversationController,
        payload: ForwardMessagePayload,
        started: AtomicBoolean,
        verifyJobRef: AtomicReference<Job?>,
        gate: CompletableDeferred<Boolean>,
        onPruned: (verifying: Boolean) -> Unit,
    ) {
        composeRule.setContent {
            val coordinator =
                rememberForwardSheetSubmitCoordinator(
                    appState = conversation.appState,
                    requestId = "prune-dest-cancel",
                    sourceAccountRef = conversation.boundAccountRef,
                    payloads = listOf(payload),
                    canSubmit = { true },
                    verifySubmit = {
                        verifyJobRef.set(currentCoroutineContext()[Job])
                        started.set(true)
                        gate.await()
                    },
                    onDismiss = {},
                )
            ForwardConfirmGate(
                enabled = !coordinator.verifying,
                deferConfirmDismiss = true,
                onDismissStart = coordinator::onDismissStart,
                onSelectionMutated = coordinator::onSelectionMutated,
                asyncStartFailed = coordinator.startFailed,
            ) {
                ForwardMessagePickerFullScreen(
                    appState = conversation.appState,
                    messageCount = 1,
                    attachmentCount = 0,
                    originGroupIdHex = conversation.group.groupIdHex,
                    sourceAccountRef = conversation.boundAccountRef,
                    onDismiss = coordinator::onPickerDismiss,
                    onForward = { dest, ids -> coordinator.onForward(dest, ids, emptyMap()) },
                    initialDestinationAccountRef = conversation.boundAccountRef,
                    initialSelectedGroupIds = listOf("dest-a"),
                    onPickerStateChanged = { dest, selectedIds, _ ->
                        if (started.get() && selectedIds.isEmpty()) onPruned(coordinator.verifying)
                        coordinator.onPickerSelectionChanged(dest, selectedIds, conversation.group.groupIdHex)
                    },
                )
            }
        }
    }

    /** Waits until the picker's confirm button is enabled. */
    private fun awaitConfirmEnabled() = composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)
}
