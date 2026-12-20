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
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardTrackers
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredProbeVerdict
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredSourceVerdict
import dev.ipf.whitenoise.android.ui.conversation.messages.canSubmitRestoredForward
import dev.ipf.whitenoise.android.ui.conversation.messages.verifyRestoredForwardForSubmit
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 12 regressions covering MDK-only caption edits during native slot probes on unchanged timelines (live and
 * restored), prompt restored off-window retries after unrelated timeline updates, and restored verdict timeline/epoch
 * fencing against stale observer or confirm overwrites.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound12RegressionTest {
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
     * An MDK-only caption edit to off-window A during native-only B's suspended live batch probe (with unchanged
     * controller timeline) is caught by post-probe off-window re-validation and rejected.
     */
    @Test
    fun liveBatchMdkOnlyCaptionEditDuringNativeProbeIsRejectedOnUnchangedTimeline() {
        val (idA, idB) = "fb".repeat(32) to "fc".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/fb")
        val recordA = AtomicReference(ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a-before"))
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "b-native")
        val aLookups = AtomicInteger(0)
        val (probePaused, confirmProbeArmed) = AtomicBoolean(false) to AtomicBoolean(false)
        val releaseProbe = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA.get(), recordB),
                onOpenMessageWindow = { id ->
                    if (id == idA) recordA.get().also { aLookups.incrementAndGet() } else null
                },
            ) { targets ->
                if (confirmProbeArmed.compareAndSet(true, false)) {
                    probePaused.set(true)
                    assertTrue(releaseProbe.await(5, TimeUnit.SECONDS))
                }
                targets.map { localAssetFixture("native-ok", 128uL) }
            }
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountFullBatchHost(conversation, selected, actionStates, timelineState)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(idA, idB))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")

        val withoutA = conversation.timeline.filterNot { it.record.messageIdHex == idA }
        setControllerTimeline(conversation, timelineState, withoutA)
        awaitConfirmEnabled()
        val versionBefore = conversation.timelineVersioned.version
        confirmProbeArmed.set(true)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { probePaused.get() && aLookups.get() == 1 }
            recordA.set(editedMediaRecord(idA, 2uL, refA, "a-edited-mdk-only", 60uL))
            releaseProbe.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
            assertTrue("timeline stayed unchanged", conversation.timelineVersioned.version == versionBefore)
            assertTrue("A must be re-validated after native probe", aLookups.get() >= 2)
            assertNull(conversation.appState.forwarding.state.value)
            assertNull(selected[idA]?.action?.forwardPayload)
            assertNull(store.current)
        } finally {
            releaseProbe.countDown()
        }
    }

    /**
     * An MDK-only caption edit to off-window restored A during native-only B's suspended probe (with unchanged
     * controller timeline) is caught by post-probe restored re-validation and discards the pending request.
     */
    @Test
    fun restoredMdkOnlyCaptionEditDuringNativeProbeIsRejectedOnUnchangedTimeline() {
        val (idA, idB) = "e1".repeat(32) to "e2".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e1")
        val recordA = AtomicReference(ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a-before"))
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "b-native")
        val aLookups = AtomicInteger(0)
        val (probePaused, confirmProbeArmed) = AtomicBoolean(false) to AtomicBoolean(false)
        val releaseProbe = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA.get(), recordB),
                onOpenMessageWindow = { id ->
                    if (id == idA) recordA.get().also { aLookups.incrementAndGet() } else null
                },
            ) { targets ->
                if (confirmProbeArmed.compareAndSet(true, false)) {
                    probePaused.set(true)
                    assertTrue(releaseProbe.await(5, TimeUnit.SECONDS))
                }
                targets.map { localAssetFixture("native-ok", 128uL) }
            }
        conversation.timeline = conversation.timeline.filterNot { it.record.messageIdHex == idA }
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "a-before", listOf(ForwardAttachmentSource(0, refA))),
                ForwardMessagePayload.Media(
                    gid,
                    idB,
                    "b-native",
                    listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
                ),
            )
        store.save(ForwardTestPendingStore.pendingRequest("restored-mdk-probe", conversation, payloads, "dest-a"))
        mountRestoredHost(conversation)
        awaitConfirmEnabled()
        val initialLookups = aLookups.get()
        val versionBefore = conversation.timelineVersioned.version
        confirmProbeArmed.set(true)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { probePaused.get() && aLookups.get() > initialLookups }
            recordA.set(editedMediaRecord(idA, 2uL, refA, "a-edited-mdk-only", 70uL))
            releaseProbe.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            assertTrue("timeline stayed unchanged", conversation.timelineVersioned.version == versionBefore)
            assertTrue("A must be re-validated after native probe", aLookups.get() >= initialLookups + 2)
            assertNull(conversation.appState.forwarding.state.value)
        } finally {
            releaseProbe.countDown()
        }
    }

    /** An unrelated timeline update during an initial restored off-window lookup retries promptly without 60s wait. */
    @Test
    fun unrelatedTimelineUpdateDuringRestoredInitialLookupRetriesPromptly() {
        val msgId = "fd".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/fd")
        val record = ForwardTestPendingStore.mediaRecord(msgId, 2uL, ref, "ready")
        val lookups = AtomicInteger(0)
        val firstLookupStarted = AtomicBoolean(false)
        val releaseFirstLookup = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(record),
                onOpenMessageWindow = { id ->
                    if (id == msgId) {
                        if (lookups.incrementAndGet() == 1) {
                            firstLookupStarted.set(true)
                            assertTrue(releaseFirstLookup.await(5, TimeUnit.SECONDS))
                        }
                        record
                    } else {
                        null
                    }
                },
            ) { emptyList() }
        val unrelated = conversation.timeline.filterNot { it.record.messageIdHex == msgId }
        conversation.timeline = emptyList()
        val store = ForwardTestPendingStore.install(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val gid = conversation.group.groupIdHex
        val payload = ForwardMessagePayload.Media(gid, msgId, "ready", listOf(ForwardAttachmentSource(0, ref)))
        store.save(ForwardTestPendingStore.pendingRequest("restored-shift", conversation, listOf(payload), "dest-a"))
        mountRestoredHost(conversation)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { firstLookupStarted.get() }
            composeRule.runOnIdle { conversation.timeline = unrelated }
            releaseFirstLookup.countDown()
            awaitConfirmEnabled()
            assertTrue("observer must retry immediately after timeline shift", lookups.get() >= 2)
        } finally {
            releaseFirstLookup.countDown()
        }
    }

    /** Restored trackers reject a stale confirm probe hit after a newer authoritative miss lands. */
    @Test
    fun restoredTrackersFenceStaleConfirmProbeHitAfterNewerAuthoritativeMiss() {
        val msgId = "e3".repeat(32)
        val record = ForwardTestPendingStore.mediaRecord(msgId, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "fence")
        val confirmPaused = AtomicBoolean(false)
        val releaseConfirm = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(record)) { targets ->
                confirmPaused.set(true)
                assertTrue(releaseConfirm.await(5, TimeUnit.SECONDS))
                targets.map { localAssetFixture("stale-confirm-hit", 64uL) }
            }
        val payload = locatorlessMediaPayload(conversation, msgId, "fence")
        val request = ForwardTestPendingStore.pendingRequest("restored-fence", conversation, listOf(payload), "dest-a")
        val trackers = RestoredForwardTrackers(conversation.appState, conversation, request)
        val account = requireNotNull(conversation.boundAccountRef)
        val generation = conversation.appState.runtimeGeneration
        val revision = conversation.appState.mediaCacheRevision.value
        val slot = ForwardLocalAttachmentSlot(msgId, 0)
        val scopeRef = AtomicReference<CoroutineScope>()
        composeRule.setContent { scopeRef.set(rememberCoroutineScope()) }
        composeRule.waitForIdle()
        val confirmResult = AtomicReference<Boolean?>(null)
        scopeRef.get().launch {
            confirmResult.set(
                verifyRestoredForwardForSubmit(
                    conversation.appState,
                    conversation,
                    account,
                    generation,
                    listOf(payload),
                    trackers,
                ),
            )
        }
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { confirmPaused.get() }
            val newerMiss = RestoredProbeVerdict(account, generation, revision, listOf(slot), emptySet(), true)
            assertTrue(trackers.publishProbeVerdict(newerMiss, listOf(slot), trackers.probeInvalidationEpoch))
            releaseConfirm.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { confirmResult.get() != null }
            assertFalse("stale confirm hit must fail closed after newer miss", confirmResult.get() == true)
            val verdict = trackers.probeVerdict.value
            assertTrue(verdict?.authoritative == true && verdict.available.isEmpty())
        } finally {
            releaseConfirm.countDown()
        }
    }

    /** Restored submit validation rejects an off-window verdict stamped against an earlier timeline version. */
    @Test
    fun canSubmitRestoredForwardRejectsPreviousTimelineWindowVerdict() {
        val msgId = "e4".repeat(32)
        val record = ForwardTestPendingStore.mediaRecord(msgId, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "window")
        val conversation =
            createForwardLocalProbeController(controllers, extraRecords = listOf(record)) { emptyList() }
        val payload = locatorlessMediaPayload(conversation, msgId, "window")
        val request = ForwardTestPendingStore.pendingRequest("restored-win", conversation, listOf(payload), "dest-a")
        val account = requireNotNull(conversation.boundAccountRef)
        val generation = conversation.appState.runtimeGeneration
        val revision = conversation.appState.mediaCacheRevision.value
        val slot = ForwardLocalAttachmentSlot(msgId, 0)
        val staleVersion = conversation.timelineVersioned.version
        conversation.timeline = emptyList()
        val staleSourceVerdict =
            RestoredSourceVerdict(
                accountRef = account,
                runtimeGeneration = generation,
                outcomesByMessageId = mapOf(msgId to ForwardOffWindowSourceOutcome.Valid),
                verifiedViaMdk = setOf(msgId),
                timelineVersion = staleVersion,
            )
        val validProbe = RestoredProbeVerdict(account, generation, revision, listOf(slot), setOf(slot), true)
        assertFalse(
            "previous timeline window verdict cannot authorize canSubmitRestoredForward",
            canSubmitRestoredForward(
                conversation.appState,
                conversation,
                request,
                listOf(payload),
                staleSourceVerdict,
                validProbe,
            ),
        )
    }

    /** Builds a locator-less media forward payload bound to [conversation] and [msgId]. */
    private fun locatorlessMediaPayload(
        conversation: ConversationController,
        msgId: String,
        caption: String,
    ) = ForwardMessagePayload.Media(
        conversation.group.groupIdHex,
        msgId,
        caption,
        listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
    )

    /** Returns an edited media record fixture for [messageId] with [caption]. */
    private fun editedMediaRecord(
        messageId: String,
        createdAt: ULong,
        ref: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        caption: String,
        editedAt: ULong,
    ) = ForwardTestPendingStore.mediaRecord(messageId, createdAt, ref, caption).copy(
        edit = TimelineEditSummaryFfi(1uL, "edit-$messageId", editedAt),
    )

    /** Mounts [RestoredForwardRequestHost] with a 60s native freshness interval. */
    private fun mountRestoredHost(conversation: ConversationController) {
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
    }

    /** Mounts the production batch observer, [BatchForwardSnapshotEffect], and [BatchForwardSheetHost]. */
    private fun mountFullBatchHost(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        timelineState: MutableState<List<TimelineMessage>>,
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
                    appState = conversation.appState,
                )
            val batch =
                ConversationBatchSelection(
                    selectionMode = selected.isNotEmpty(),
                    uiState = uiState,
                    selectedMessages = selected,
                    actionStates = actionStates,
                    deleteStates = remember { ConversationBatchDeleteStates() },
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
                    freshnessIntervalMs = 60_000L,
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

    /** Selects [messageIds] in [selected] and waits for forward payloads and off-window retention. */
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
    ) = ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, groupIds)

    /** Waits until the picker's confirm button is enabled. */
    private fun awaitConfirmEnabled() = composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)
}
