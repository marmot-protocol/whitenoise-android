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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 12 regressions covering MDK-only caption edits during native slot probes on unchanged timelines (live and
 * restored), stable restored off-window lookups across unrelated incoming rows with fresh submit checks, and
 * restored verdict fencing against stale observer or confirm overwrites.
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
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountFullBatchHost(conversation, selected, actionStates, timelineState)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(idA, idB))
        openBatchSnapshotAndSelectDest(actionStates, payloads, "dest-a")

        val withoutA = conversation.timeline.filterNot { it.record.messageIdHex == idA }
        composeRule.runOnIdle {
            conversation.timeline = withoutA
            timelineState.value = withoutA
            Snapshot.sendApplyNotifications()
        }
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
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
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

    /**
     * Holding one restored off-window lookup while multiple unrelated rows arrive does not cancel or restart it;
     * Confirm becomes available when that lookup completes, and tapping Confirm still runs a fresh MDK check.
     */
    @Test
    fun unrelatedTimelineUpdatesWhileRestoredLookupIsHeldDoNotCancelAndEnableConfirmOnCompletion() {
        val msgId = "fd".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/fd")
        val record = ForwardTestPendingStore.mediaRecord(msgId, 2uL, ref, "ready")
        val unrelatedA = ForwardTestPendingStore.mediaRecord("fa".repeat(32), 3uL, ref, "incoming-1")
        val unrelatedB = ForwardTestPendingStore.mediaRecord("f9".repeat(32), 4uL, ref, "incoming-2")
        val unrelatedC = ForwardTestPendingStore.mediaRecord("f8".repeat(32), 5uL, ref, "incoming-3")
        val lookups = AtomicInteger(0)
        val firstLookupStarted = AtomicBoolean(false)
        val releaseFirstLookup = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(record, unrelatedA, unrelatedB, unrelatedC),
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
        val unrelatedRows = conversation.timeline.filterNot { it.record.messageIdHex == msgId }
        assertTrue("fixture must provide multiple unrelated rows", unrelatedRows.size >= 3)
        val store = installRestoredOffWindowRequest(conversation, "restored-shift", msgId, ref, "ready")
        mountRestoredHost(conversation)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { firstLookupStarted.get() }
            for (count in 1..unrelatedRows.size) {
                composeRule.runOnIdle {
                    conversation.timeline = unrelatedRows.take(count)
                    Snapshot.sendApplyNotifications()
                }
            }
            composeRule.waitForIdle()
            assertFalse("Confirm must remain disabled while held lookup is in flight", isConfirmEnabled())
            assertEquals("unrelated timeline updates must not cancel or restart lookup", 1, lookups.get())
            releaseFirstLookup.countDown()
            awaitConfirmEnabled()
            assertEquals("single held lookup must enable Confirm without retrying", 1, lookups.get())

            composeRule.onNodeWithTag("forward.confirm").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            assertTrue("Confirm must still run a fresh off-window check on submit", lookups.get() >= 2)
            assertNotNull(
                "Confirm must start forwarding after fresh submit check",
                conversation.appState.forwarding.state.value,
            )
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
        val confirmResult = AtomicReference<Boolean?>(null)
        composeScope().launch {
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

    /** Restored submit validation rejects an off-window payload that lacks MDK verification proof. */
    @Test
    fun canSubmitRestoredForwardRejectsUnverifiedOffWindowPayload() {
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
        conversation.timeline = emptyList()
        val unverifiedSourceVerdict =
            RestoredSourceVerdict(
                accountRef = account,
                runtimeGeneration = generation,
                outcomesByMessageId = mapOf(msgId to ForwardOffWindowSourceOutcome.Valid),
                verifiedViaMdk = emptySet(),
            )
        val validProbe = RestoredProbeVerdict(account, generation, revision, listOf(slot), setOf(slot), true)
        assertFalse(
            "an off-window verdict without MDK proof cannot authorize canSubmitRestoredForward",
            canSubmitRestoredForward(
                conversation.appState,
                conversation,
                request,
                listOf(payload),
                unverifiedSourceVerdict,
                validProbe,
            ),
        )
    }

    /**
     * Unrelated timeline updates after initial restored validation keep Confirm enabled without redundant background
     * lookups, while tapping Confirm still runs a fresh MDK check that catches an off-window caption edit.
     */
    @Test
    fun unrelatedTimelineUpdatesKeepConfirmEnabledAndFreshSubmitCheckCatchesOffWindowEdit() {
        val msgId = "e5".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e5")
        val record = AtomicReference(ForwardTestPendingStore.mediaRecord(msgId, 2uL, ref, "post-settle"))
        val lookups = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(record.get()),
                onOpenMessageWindow = { id ->
                    if (id == msgId) record.get().also { lookups.incrementAndGet() } else null
                },
            ) { emptyList() }
        val unrelated = conversation.timeline.filterNot { it.record.messageIdHex == msgId }
        val store = installRestoredOffWindowRequest(conversation, "restored-post-settle", msgId, ref, "post-settle")
        mountRestoredHost(conversation)
        composeRule.waitUntil(timeoutMillis = 5_000) { lookups.get() == 1 && isConfirmEnabled() }

        composeRule.runOnIdle {
            conversation.timeline = unrelated
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertTrue("Confirm must stay enabled across unrelated timeline updates", isConfirmEnabled())
        assertEquals("unrelated timeline updates must not trigger redundant lookups", 1, lookups.get())

        record.set(editedMediaRecord(msgId, 2uL, ref, "edited-before-submit", 80uL))
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
        assertTrue("Confirm must run a fresh MDK check on submit", lookups.get() >= 2)
        assertNull(
            "fresh submit check must reject edited off-window source",
            conversation.appState.forwarding.state.value,
        )
    }

    /**
     * Cancelling an intermediate restored Confirm retry (after Pass 1 completed while a selected sibling moved
     * off-window) schedules observer recovery in `finally` without bumping `sourceRecoveryEpoch` before cancellation.
     */
    @Test
    fun cancellingIntermediateRestoredConfirmRetrySchedulesObserverRecovery() {
        val (idA, idB) = "e6".repeat(32) to "e7".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/e6")
        val recordA = ForwardTestPendingStore.mediaRecord(idA, 2uL, ref, "cancel-a")
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, ref, "cancel-b")
        val callsA = AtomicInteger(0)
        val (pass1Paused, pass2Paused) = AtomicBoolean(false) to AtomicBoolean(false)
        val (releasePass1, releasePass2) = CountDownLatch(1) to CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA, recordB),
                onOpenMessageWindow = { id ->
                    if (id == idA) {
                        when (callsA.incrementAndGet()) {
                            1 -> pass1Paused.set(true).also { assertTrue(releasePass1.await(5, TimeUnit.SECONDS)) }
                            2 -> pass2Paused.set(true).also { assertTrue(releasePass2.await(5, TimeUnit.SECONDS)) }
                        }
                        recordA
                    } else {
                        recordB.takeIf { id == idB }
                    }
                },
            ) { emptyList() }
        conversation.timeline = conversation.timeline.filter { it.record.messageIdHex == idB }
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "cancel-a", listOf(ForwardAttachmentSource(0, ref))),
                ForwardMessagePayload.Media(gid, idB, "cancel-b", listOf(ForwardAttachmentSource(0, ref))),
            )
        val trackers =
            RestoredForwardTrackers(
                conversation.appState,
                conversation,
                ForwardTestPendingStore.pendingRequest("restored-cancel", conversation, payloads, "dest-a"),
            )
        val job = launchVerifyAllOffWindow(conversation, payloads, trackers)
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { pass1Paused.get() }
            composeRule.runOnIdle { conversation.timeline = emptyList() }
            releasePass1.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { pass2Paused.get() }
            assertEquals("no mid-loop recovery bump", 0, trackers.sourceRecoveryEpoch.intValue)
            assertTrue(trackers.offWindowVerdict.value?.let { idB !in it.verifiedViaMdk } == true)
            job.cancel()
            releasePass2.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { job.isCompleted }
            assertEquals("cancellation must schedule recovery", 1, trackers.sourceRecoveryEpoch.intValue)
        } finally {
            releasePass1.countDown()
            releasePass2.countDown()
        }
    }

    /** Launches [RestoredSourceVerdict.verifyAllOffWindow] on the Compose test scope. */
    private fun launchVerifyAllOffWindow(
        conversation: ConversationController,
        payloads: List<ForwardMessagePayload.Media>,
        trackers: RestoredForwardTrackers,
    ) = composeScope().launch {
        RestoredSourceVerdict.verifyAllOffWindow(
            conversation.appState,
            conversation,
            conversation.boundAccountRef,
            conversation.appState.runtimeGeneration,
            payloads,
            trackers,
        )
    }

    /** Captures a Compose [CoroutineScope] bound to [composeRule]'s test clock. */
    private fun composeScope(): CoroutineScope {
        val ref = AtomicReference<CoroutineScope>()
        composeRule.setContent { ref.set(rememberCoroutineScope()) }
        composeRule.waitForIdle()
        return requireNotNull(ref.get())
    }

    /** Clears the timeline, installs destination chats and saves one restored off-window media request. */
    @Suppress("LongParameterList")
    private fun installRestoredOffWindowRequest(
        conversation: ConversationController,
        requestId: String,
        msgId: String,
        ref: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        caption: String,
    ): ForwardTestPendingStore {
        conversation.timeline = emptyList()
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val payload =
            ForwardMessagePayload.Media(
                conversation.group.groupIdHex,
                msgId,
                caption,
                listOf(ForwardAttachmentSource(0, ref)),
            )
        store.save(ForwardTestPendingStore.pendingRequest(requestId, conversation, listOf(payload), "dest-a"))
        return store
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
                    selected,
                    conversation.group.groupIdHex,
                    conversation.boundAccountRef,
                    conversation.appState.runtimeGeneration,
                    ComposerGate.COMPOSER,
                    false,
                    conversation.appState,
                )
            val batch =
                ConversationBatchSelection(
                    selected.isNotEmpty(),
                    uiState,
                    selected,
                    actionStates,
                    remember { ConversationBatchDeleteStates() },
                    remember { ClipboardCopier(context, {}, {}) },
                    remember { DocumentSaveFallback { _, _, _, _ -> } },
                )
            LaunchedEffect(conversation, rows) {
                observeBatchSelectionCache(
                    conversation,
                    selected,
                    index,
                    emptySet(),
                    10uL,
                    revisionState,
                    actionStates,
                    60_000L,
                )
            }
            BatchForwardSnapshotEffect(batch)
            BatchForwardSheetHost(conversation.appState, conversation, selected, actionStates) {
                actionStates.forwardSnapshot.value = null
                selected.clear()
            }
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
        composeRule.runOnIdle {
            messageIds.forEach { id -> selected[id] = projected.getValue(id) }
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

    /** Waits until the picker's confirm button is enabled. */
    private fun awaitConfirmEnabled() = composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)
}
