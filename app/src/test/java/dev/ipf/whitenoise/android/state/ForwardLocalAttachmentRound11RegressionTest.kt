package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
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
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
import dev.ipf.whitenoise.android.ui.conversation.verifyBatchForwardForSubmit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertFalse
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
 * Round 11 regressions covering re-validation of previously MDK-verified rows after a second eviction during another
 * lookup, restored A/B/C off-window validation across in-memory shortcuts, bidirectional observer/confirm epoch
 * fencing, continued refresh after an indeterminate confirm following a host-cache trim, and clearing
 * last-known native availability when selection empties.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound11RegressionTest {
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

    /**
     * When previously MDK-verified off-window A re-enters the timeline unchanged, leaves again, and is edited in MDK
     * while B's lookup suspends, confirm-time verification re-validates A in MDK and rejects the batch.
     */
    @Test
    fun previouslyMdkVerifiedRowReEvictedDuringAnotherLookupIsRevalidated() {
        val idA = "f1".repeat(32)
        val idB = "f2".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/f1")
        val refB = ForwardTestPendingStore.locatorPhoto("https://blossom.example/f2")
        val recordA = AtomicReference(ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a-before"))
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, refB, "b-ok")
        val aCalls = AtomicInteger(0)
        val bStarted = AtomicBoolean(false)
        val releaseB = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA.get(), recordB),
                onOpenMessageWindow = { id ->
                    when (id) {
                        idA -> recordA.get().also { aCalls.incrementAndGet() }
                        idB ->
                            recordB.also {
                                if (bStarted.compareAndSet(false, true)) {
                                    assertTrue(releaseB.await(5, TimeUnit.SECONDS))
                                }
                            }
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
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(idA, idB))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")

        setControllerTimeline(conversation, timelineState, emptyList())
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { bStarted.get() && aCalls.get() == 1 }
        setControllerTimeline(conversation, timelineState, fullTimeline.filter { it.record.messageIdHex == idA })
        setControllerTimeline(conversation, timelineState, emptyList())
        recordA.set(
            ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a-edited").copy(
                edit = TimelineEditSummaryFfi(1uL, "edit-$idA", 40uL),
            ),
        )
        releaseB.countDown()

        composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
        assertTrue("A must be re-validated in MDK after timeline shifted during B's lookup", aCalls.get() >= 2)
        assertNull(conversation.appState.forwarding.state.value)
        assertNull(selected[idA]?.action?.forwardPayload)
        assertNull(store.current)
    }

    /**
     * Restored A/B/C forwarding rejects a stale B caption when B temporarily re-enters the timeline during A's
     * lookup (taking the in-memory shortcut) and is evicted again and edited during C's lookup.
     */
    @Test
    fun restoredOffWindowBatchRevalidatesRowEvictedAfterInMemoryShortcut() {
        val (idA, idB, idC) = Triple("f3".repeat(32), "f4".repeat(32), "f5".repeat(32))
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/f3")
        val refB = ForwardTestPendingStore.locatorPhoto("https://blossom.example/f4")
        val refC = ForwardTestPendingStore.locatorPhoto("https://blossom.example/f5")
        val recordA = ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a")
        val recordB = AtomicReference(ForwardTestPendingStore.mediaRecord(idB, 3uL, refB, "b-before"))
        val recordC = ForwardTestPendingStore.mediaRecord(idC, 4uL, refC, "c")
        val confirmPhase = AtomicBoolean(false)
        val (aStarted, cStarted) = AtomicBoolean(false) to AtomicBoolean(false)
        val (releaseA, releaseC) = CountDownLatch(1) to CountDownLatch(1)
        val initialLookups = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA, recordB.get(), recordC),
                onOpenMessageWindow = { id ->
                    if (!confirmPhase.get()) initialLookups.incrementAndGet()
                    when (id) {
                        idA -> awaitConfirmLatch(confirmPhase, aStarted, releaseA, recordA)
                        idB -> recordB.get()
                        idC -> awaitConfirmLatch(confirmPhase, cStarted, releaseC, recordC)
                        else -> null
                    }
                },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val fullTimeline = conversation.timeline
        conversation.timeline = emptyList()
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "a", listOf(ForwardAttachmentSource(0, refA))),
                ForwardMessagePayload.Media(gid, idB, "b-before", listOf(ForwardAttachmentSource(0, refB))),
                ForwardMessagePayload.Media(gid, idC, "c", listOf(ForwardAttachmentSource(0, refC))),
            )
        store.save(ForwardTestPendingStore.pendingRequest("restored-abc", conversation, payloads, "dest-a"))
        mountRestoredHost(conversation)
        composeRule.waitUntil(timeoutMillis = 5_000) { initialLookups.get() >= 3 && isConfirmEnabled() }
        confirmPhase.set(true)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { aStarted.get() }
        composeRule.runOnIdle { conversation.timeline = fullTimeline.filter { it.record.messageIdHex == idB } }
        releaseA.countDown()
        composeRule.waitUntil(timeoutMillis = 5_000) { cStarted.get() }
        assertTrue("restored request must survive until Confirm rejects B", store.current != null)
        composeRule.runOnIdle { conversation.timeline = emptyList() }
        recordB.set(editedRecord(idB, 3uL, refB, "b-edited", 50uL))
        releaseC.countDown()
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
        assertNull(conversation.appState.forwarding.state.value)
    }

    /**
     * A suspended Confirm hit that read both album slots before eviction cannot overwrite a newer periodic observer's
     * authoritative miss and returns false directly through `observerInvalidatedBatchSelection`.
     */
    @Test
    fun suspendedConfirmHitCannotOverwriteNewerObserverAuthoritativeMiss() {
        val albumId = "f6".repeat(32)
        val ref1 =
            FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                ciphertextSha256 = "f7".repeat(32),
                plaintextSha256 = "f8".repeat(32),
                fileName = "album-1.png",
            )
        val albumRecord = ForwardTestPendingStore.albumRecord(albumId, FORWARD_TEST_LOCATORLESS_PHOTO, ref1)
        val (confirmPaused, slot1Evicted) = AtomicBoolean(false) to AtomicBoolean(false)
        val pauseConfirm = AtomicBoolean(false)
        val releaseConfirm = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(albumRecord)) { targets ->
                if (pauseConfirm.compareAndSet(true, false)) {
                    confirmPaused.set(true)
                    assertTrue(releaseConfirm.await(5, TimeUnit.SECONDS))
                    targets.map { localAssetFixture("confirm-stale-${it.attachmentIndex}", 64uL) }
                } else {
                    targets.map { t ->
                        val evicted = slot1Evicted.get() && t.attachmentIndex == 1u
                        localAssetFixture(if (evicted) null else "obs-${t.attachmentIndex}", if (evicted) 0uL else 64uL)
                    }
                }
            }
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val freshness = mutableStateOf(60_000L)
        val scopeRef = AtomicReference<CoroutineScope>()
        val rows = mutableStateOf(conversation.timeline)
        mountFullBatchHost(conversation, selected, actionStates, rows, freshness, scopeRef)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(albumId))
        composeRule.runOnIdle { actionStates.forwardSnapshot.value = payloads }
        pauseConfirm.set(true)
        val confirmResult =
            launchBatchSubmitVerification(scopeRef.get(), payloads, conversation, selected, actionStates)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { confirmPaused.get() }
            slot1Evicted.set(true)
            composeRule.runOnIdle { freshness.value = 40L }
            composeRule.waitUntil(timeoutMillis = 5_000) {
                actionStates.observerMissEpoch > 0L && selected[albumId]?.action?.forwardPayload == null
            }
            releaseConfirm.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { confirmResult.get() != null }
            assertFalse("stale confirm must return false after observer miss", confirmResult.get() == true)
            val slot1Verdict = actionStates.settledNativeSlots[ForwardLocalAttachmentSlot(albumId, 1)]
            assertTrue(slot1Verdict?.authoritative == true && !slot1Verdict.available)
            assertNull(selected[albumId]?.action?.forwardPayload)
        } finally {
            releaseConfirm.countDown()
        }
    }

    /**
     * When a host-cache trim triggers an initial observer and the real `verifyBatchForwardForSubmit` exhausts
     * transient retries first (empty `lastKnownAvailableNativeSlots`), the observer keeps refreshing and recovers.
     */
    @Test
    fun cacheTrimDuringIndeterminateConfirmKeepsObserverRefreshingUntilRecovery() {
        val msgId = "f9".repeat(32)
        val record = ForwardTestPendingStore.mediaRecord(msgId, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "trim")
        val failProbe = AtomicBoolean(false)
        val observerPaused = AtomicBoolean(false)
        val releaseObserver = CountDownLatch(1)
        val pauseNextObserver = AtomicBoolean(false)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(record)) { targets ->
                if (pauseNextObserver.compareAndSet(true, false)) {
                    observerPaused.set(true)
                    assertTrue(releaseObserver.await(5, TimeUnit.SECONDS))
                }
                if (failProbe.get()) throw IOException("transient keep busy")
                targets.map { localAssetFixture("recovered", 128uL) }
            }
        val account = requireNotNull(conversation.boundAccountRef)
        val cacheKey = mediaCacheKey(account, conversation.group.groupIdHex, msgId, 0)
        conversation.appState.cacheMediaPlaintext(cacheKey, byteArrayOf(1, 2, 3))
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val scopeRef = AtomicReference<CoroutineScope>()
        mountFullBatchHost(
            conversation,
            selected,
            actionStates,
            mutableStateOf(conversation.timeline),
            mutableStateOf(40L),
            scopeRef,
        )
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(msgId))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")

        pauseNextObserver.set(true)
        failProbe.set(true)
        composeRule.runOnIdle {
            conversation.appState.removeMediaMemoryCacheEntry(cacheKey)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { observerPaused.get() }
        assertTrue("lastKnownAvailableNativeSlots must be empty", actionStates.lastKnownAvailableNativeSlots.isEmpty())

        val confirmResult =
            launchBatchSubmitVerification(scopeRef.get(), payloads, conversation, selected, actionStates)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { confirmResult.get() != null }
            assertFalse("indeterminate confirm must fail closed", confirmResult.get() == true)
            assertFalse("confirm must be disabled after indeterminate confirm", isConfirmEnabled())
            failProbe.set(false)
            releaseObserver.countDown()
            awaitConfirmEnabled()
            assertTrue(canSubmitBatchForward(payloads, conversation, actionStates))
        } finally {
            releaseObserver.countDown()
        }
    }

    /** Clearing selection empties `lastKnownAvailableNativeSlots` so reselecting evicted media fails closed. */
    @Test
    fun clearingSelectionClearsLastKnownAvailableNativeSlots() {
        val msgId = "fa".repeat(32)
        val record = ForwardTestPendingStore.mediaRecord(msgId, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "reselect")
        val failProbe = AtomicBoolean(false)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(record)) { targets ->
                if (failProbe.get()) throw IOException("transient keep busy")
                targets.map { localAssetFixture("initial", 128uL) }
            }
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountFullBatchHost(conversation, selected, actionStates, timelineState)
        selectBatchMediaRows(conversation, selected, actionStates, listOf(msgId))
        assertTrue(actionStates.lastKnownAvailableNativeSlots.isNotEmpty())

        composeRule.runOnIdle {
            selected.clear()
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.lastKnownAvailableNativeSlots.isEmpty() }

        failProbe.set(true)
        val freshSelection = projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(msgId)
        composeRule.runOnIdle {
            selected[msgId] = freshSelection
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { !actionStates.forwardProbeInFlight.value }
        assertNull("reselected evicted media must fail closed", selected[msgId]?.action?.forwardPayload)
    }

    /** Mounts [RestoredForwardRequestHost] with a 60s native freshness interval. */
    private fun mountRestoredHost(conversation: ConversationController) {
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
    }

    /** Returns an edited media record fixture for [messageId] with [caption]. */
    private fun editedRecord(
        messageId: String,
        createdAt: ULong,
        ref: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        caption: String,
        editedAt: ULong,
    ) = ForwardTestPendingStore.mediaRecord(messageId, createdAt, ref, caption).copy(
        edit = TimelineEditSummaryFfi(1uL, "edit-$messageId", editedAt),
    )

    /** Launches [verifyBatchForwardForSubmit] on [scope] and captures its boolean verdict. */
    private fun launchBatchSubmitVerification(
        scope: CoroutineScope,
        payloads: List<ForwardMessagePayload>,
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ): AtomicReference<Boolean?> {
        val result = AtomicReference<Boolean?>(null)
        scope.launch {
            result.set(
                verifyBatchForwardForSubmit(payloads, conversation, conversation.appState, selected, actionStates),
            )
        }
        return result
    }

    /** Pauses once during the confirm phase until [release] fires, then returns [record]. */
    private fun awaitConfirmLatch(
        confirmPhase: AtomicBoolean,
        started: AtomicBoolean,
        release: CountDownLatch,
        record: dev.ipf.marmotkit.TimelineMessageRecordFfi,
    ): dev.ipf.marmotkit.TimelineMessageRecordFfi {
        if (confirmPhase.get() && started.compareAndSet(false, true)) {
            assertTrue("confirm lookup latch timed out", release.await(5, TimeUnit.SECONDS))
        }
        return record
    }

    /** Mounts the production observer, [BatchForwardSnapshotEffect], and [BatchForwardSheetHost] together. */
    @Suppress("LongParameterList")
    private fun mountFullBatchHost(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        timelineState: MutableState<List<TimelineMessage>>,
        freshnessState: MutableState<Long> = mutableStateOf(60_000L),
        scopeRef: AtomicReference<CoroutineScope>? = null,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            val scope = rememberCoroutineScope()
            scopeRef?.set(scope)
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val rows = timelineState.value
            val freshnessMs = freshnessState.value
            val selectable = projectSelectableMessages(rows, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(rows, lazyOf(selectable))
            val uiState =
                rememberConversationBatchSelectionUiState(
                    selectedMessages = selected,
                    chatId = conversation.group.groupIdHex,
                    activeAccountRef = conversation.boundAccountRef,
                    runtimeGeneration = conversation.appState.runtimeGeneration,
                    composerGate = ComposerGate.COMPOSER,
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
            LaunchedEffect(conversation, rows, freshnessMs) {
                observeBatchSelectionCache(
                    controller = conversation,
                    selectedMessages = selected,
                    timeline = index,
                    pendingTimelineRemovedMessageIds = emptySet(),
                    eligibilityNowSeconds = 10uL,
                    mediaCacheRevisionState = revisionState,
                    actionStates = actionStates,
                    freshnessIntervalMs = freshnessMs,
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

    /** Attaches a destination [ChatsController] populated with [groupIds]. */
    private fun attachDestinationChats(
        conversation: ConversationController,
        groupIds: List<String>,
    ) {
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, groupIds)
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
