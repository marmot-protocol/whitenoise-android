package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchDeleteStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchForwardHost
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchSelection
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardTrackers
import dev.ipf.whitenoise.android.ui.conversation.messages.verifyRestoredForwardForSubmit
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 13 regression proving that unrelated timeline updates faster than the native freshness interval do not
 * starve restored native eviction detection while keeping probing metadata-only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound13RegressionTest {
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
     * Distinct unrelated timeline updates arriving faster than the freshness interval neither restart off-window A's
     * lookup nor postpone the scheduled metadata-only eviction probe for native-only B, which retires on time.
     */
    @Test
    fun unrelatedTimelineUpdatesFasterThanFreshnessIntervalDoNotPostponeNativeEvictionDetection() {
        val (idA, idB) = "d1".repeat(32) to "d2".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d1")
        val recordA = ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "off-window-a")
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, FORWARD_TEST_LOCATORLESS_PHOTO, "native-b")
        val incoming1 = timelineRecord("d3".repeat(32), 4uL, plaintext = "incoming-1")
        val incoming2 = timelineRecord("d4".repeat(32), 5uL, plaintext = "incoming-2")
        val allMethods = CopyOnWriteArrayList<String>()
        val evictB = AtomicBoolean(false)
        val (probeCalls, aLookups) = AtomicInteger(0) to AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                allMethods = allMethods,
                extraRecords = listOf(recordA, recordB, incoming1, incoming2),
                onOpenMessageWindow = { id ->
                    if (id == idA) recordA.also { aLookups.incrementAndGet() } else null
                },
            ) { targets ->
                probeCalls.incrementAndGet()
                val evicted = evictB.get()
                targets.map { localAssetFixture(if (evicted) null else "retained", if (evicted) 0uL else 128uL) }
            }
        val row1 = conversation.timeline.first { it.record.messageIdHex == incoming1.messageIdHex }
        val row2 = conversation.timeline.first { it.record.messageIdHex == incoming2.messageIdHex }
        val baseWithoutA =
            conversation.timeline.filterNot {
                it.record.messageIdHex in setOf(idA, incoming1.messageIdHex, incoming2.messageIdHex)
            }
        conversation.timeline = baseWithoutA
        val store = installRestoredBatch(conversation, idA, refA, idB)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            aLookups.get() == 1 && probeCalls.get() >= 1 && isConfirmEnabled()
        }
        composeRule.mainClock.autoAdvance = false
        try {
            evictB.set(true)
            composeRule.runOnIdle {
                conversation.timeline = baseWithoutA + row1
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeBy(60L)
            composeRule.runOnIdle {
                conversation.timeline = baseWithoutA + row1 + row2
                Snapshot.sendApplyNotifications()
            }
            composeRule.mainClock.advanceTimeBy(80L)
            waitOnPausedClock { probeCalls.get() >= 2 }
            composeRule.mainClock.autoAdvance = true
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            assertEquals("unrelated timeline updates must not restart A's lookup", 1, aLookups.get())
            assertTrue("B's eviction probe must fire on time", probeCalls.get() >= 2)
            assertNull("evicted restored request must retire", store.current)
            assertFalse("probing must stay metadata-only", "readAttachmentAsset" in allMethods)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /**
     * Confirm's off-window MDK rejection cannot be masked or retried if an older matching live projection briefly
     * reappears in the controller timeline before the held lookup finishes: the mounted picker discards the request.
     */
    @Test
    fun restoredConfirmRejectsAuthoritativeMdkInvalidEvenIfOlderLiveProjectionReappears() {
        val msgId = "d5".repeat(32)
        val ref = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d5")
        val olderRecord = ForwardTestPendingStore.mediaRecord(msgId, 2uL, ref, "before-edit")
        val editedRecord = olderRecord.copy(plaintext = "after-edit", edit = TimelineEditSummaryFfi(1uL, "ed", 90uL))
        val calls = AtomicInteger(0)
        val submitPaused = AtomicBoolean(false)
        val releaseSubmit = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(olderRecord),
                onOpenMessageWindow = { id ->
                    if (id != msgId) return@createForwardLocalProbeController null
                    if (calls.incrementAndGet() == 1) {
                        olderRecord
                    } else {
                        submitPaused.set(true)
                        assertTrue(releaseSubmit.await(5, TimeUnit.SECONDS))
                        editedRecord
                    }
                },
            ) { emptyList() }
        val timelineWithOlder = conversation.timeline
        conversation.timeline = emptyList()
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("d"))
        conversation.appState.accountListLoaded = true
        val payload =
            ForwardMessagePayload.Media(
                conversation.group.groupIdHex,
                msgId,
                "before-edit",
                listOf(ForwardAttachmentSource(0, ref)),
            )
        val request = ForwardTestPendingStore.pendingRequest("restored-reject-mask", conversation, listOf(payload), "d")
        store.save(request)
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 60_000L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { calls.get() == 1 && isConfirmEnabled() }
        composeRule.onNodeWithTag("forward.confirm").performClick()
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { submitPaused.get() }
            composeRule.runOnIdle {
                conversation.timeline = timelineWithOlder
                Snapshot.sendApplyNotifications()
            }
            releaseSubmit.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
            assertNull(
                "rejected restored request must not start forwarding",
                conversation.appState.forwarding.state.value,
            )
        } finally {
            releaseSubmit.countDown()
        }
    }

    /**
     * On multi-payload restored submit's final off-window pass, if sibling A finishes MDK lookup while B's second
     * lookup is suspended and A re-enters the timeline, gets an MDK-only edit, and leaves again, submit re-validates A
     * (3rd lookup) via the submit-only timeline fence and rejects the stale caption.
     */
    @Test
    fun restoredMultiPayloadConfirmRevalidatesSiblingReenteredAndEditedDuringPeerLookup() {
        val (idA, idB) = "d6".repeat(32) to "d7".repeat(32)
        val refA = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d6")
        val refB = ForwardTestPendingStore.locatorPhoto("https://blossom.example/d7")
        val recordA = AtomicReference(ForwardTestPendingStore.mediaRecord(idA, 2uL, refA, "a-original"))
        val recordB = ForwardTestPendingStore.mediaRecord(idB, 3uL, refB, "b-original")
        val (aLookups, bCalls) = AtomicInteger(0) to AtomicInteger(0)
        val bSecondPaused = AtomicBoolean(false)
        val releaseB = CountDownLatch(1)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA.get(), recordB),
                onOpenMessageWindow = { id ->
                    when (id) {
                        idA -> recordA.get().also { aLookups.incrementAndGet() }
                        idB -> {
                            if (bCalls.incrementAndGet() == 2) {
                                bSecondPaused.set(true)
                                assertTrue(releaseB.await(5, TimeUnit.SECONDS))
                            }
                            recordB
                        }
                        else -> null
                    }
                },
            ) { emptyList() }
        val timelineWithA = conversation.timeline.filter { it.record.messageIdHex == idA }
        conversation.timeline = emptyList()
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "a-original", listOf(ForwardAttachmentSource(0, refA))),
                ForwardMessagePayload.Media(gid, idB, "b-original", listOf(ForwardAttachmentSource(0, refB))),
            )
        val result = launchRestoredSubmitVerify(conversation, "restored-reentry", payloads, "dest-a")
        try {
            composeRule.waitUntil(timeoutMillis = 5_000) { aLookups.get() == 2 && bSecondPaused.get() }
            composeRule.runOnIdle { conversation.timeline = timelineWithA }
            composeRule.runOnIdle { conversation.timeline = emptyList() }
            recordA.set(recordA.get().copy(plaintext = "a-edited", edit = TimelineEditSummaryFfi(1uL, "ed-a", 95uL)))
            releaseB.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000) { result.get() != null }
            assertTrue("A must be re-validated a 3rd time after transition during B's final pass", aLookups.get() >= 3)
            assertFalse("stale A caption must be rejected on submit", result.get() == true)
        } finally {
            releaseB.countDown()
        }
    }

    /**
     * Removing the sole selected text message while the batch picker is open immediately blocks submission and
     * retires the picker + persisted request without waiting for [BatchForwardSnapshotEffect].
     */
    @Test
    fun deletingSoleSelectedTextBlocksBatchConfirmationAndRetiresPicker() {
        val textId = "e1".repeat(32)
        val textRecord = timelineRecord(textId, 4uL, plaintext = "hello world")
        val conversation =
            createForwardLocalProbeController(controllers = controllers, extraRecords = listOf(textRecord)) {
                emptyList()
            }
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selection = requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[textId])
        val snapshot = listOf<ForwardMessagePayload>(requireNotNull(selection.action.forwardPayload))
        val selected = mutableStateMapOf(textId to selection)
        val actionStates = ConversationBatchActionStates()
        val batch = mountBatchForwardHost(conversation, selected, actionStates)
        composeRule.runOnIdle {
            actionStates.forwardSnapshot.value = snapshot
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        val reqId = requireNotNull(actionStates.forwardRequestId.value)
        store.save(ForwardTestPendingStore.pendingRequest(reqId, conversation, snapshot, "dest-a"))
        assertTrue(canSubmitBatchForward(snapshot, conversation, actionStates) { batch.ui.forwardPayloads })
        assertNotNull(store.current)

        composeRule.runOnIdle {
            selected.remove(textId)
            Snapshot.sendApplyNotifications()
        }
        assertFalse(
            "empty live selection must immediately block batch confirmation",
            canSubmitBatchForward(snapshot, conversation, actionStates) { batch.ui.forwardPayloads },
        )
        composeRule.waitForIdle()
        assertNull("empty live selection must retire batch forward snapshot", actionStates.forwardSnapshot.value)
        assertNull("empty live selection must discard persisted forward request", store.current)
        composeRule.onNodeWithTag("forward.confirm").assertDoesNotExist()
    }

    /** Mounts [ConversationBatchForwardHost] without [BatchForwardSnapshotEffect] and returns its batch state. */
    private fun mountBatchForwardHost(
        conversation: ConversationController,
        selected: androidx.compose.runtime.snapshots.SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ): ConversationBatchSelection {
        var batchRef: ConversationBatchSelection? = null
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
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
            batchRef = batch
            ConversationBatchForwardHost(batch, conversation, conversation.appState)
        }
        composeRule.waitForIdle()
        return requireNotNull(batchRef)
    }

    /** Installs destination chats, saves the restored A/B request, and mounts [RestoredForwardRequestHost]. */
    private fun installRestoredBatch(
        conversation: ConversationController,
        idA: String,
        refA: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        idB: String,
    ): ForwardTestPendingStore {
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val gid = conversation.group.groupIdHex
        val payloads =
            listOf(
                ForwardMessagePayload.Media(gid, idA, "off-window-a", listOf(ForwardAttachmentSource(0, refA))),
                ForwardMessagePayload.Media(
                    gid,
                    idB,
                    "native-b",
                    listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
                ),
            )
        store.save(ForwardTestPendingStore.pendingRequest("restored-freshness", conversation, payloads, "dest-a"))
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 120L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        return store
    }

    /** Launches [verifyRestoredForwardForSubmit] on the Compose test scope and captures its boolean result. */
    private fun launchRestoredSubmitVerify(
        conversation: ConversationController,
        requestId: String,
        payloads: List<ForwardMessagePayload.Media>,
        destinationGroupId: String,
    ): AtomicReference<Boolean?> {
        val request = ForwardTestPendingStore.pendingRequest(requestId, conversation, payloads, destinationGroupId)
        val trackers = RestoredForwardTrackers(conversation.appState, conversation, request)
        val result = AtomicReference<Boolean?>(null)
        composeScope().launch {
            result.set(
                verifyRestoredForwardForSubmit(
                    conversation.appState,
                    conversation,
                    conversation.boundAccountRef,
                    conversation.appState.runtimeGeneration,
                    payloads,
                    trackers,
                ),
            )
        }
        return result
    }

    /** Captures a Compose [CoroutineScope] bound to [composeRule]'s test clock. */
    private fun composeScope(): CoroutineScope {
        val ref = AtomicReference<CoroutineScope>()
        composeRule.setContent { ref.set(rememberCoroutineScope()) }
        composeRule.waitForIdle()
        return requireNotNull(ref.get())
    }

    /**
     * Waits for [condition] without moving the paused test clock. [composeRule]'s `waitUntil` runs the scheduler only
     * once before it polls, so a probe step returning later from a disk read would otherwise stay queued.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun waitOnPausedClock(condition: () -> Boolean) =
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.mainClock.scheduler.runCurrent()
            condition()
        }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)
}
