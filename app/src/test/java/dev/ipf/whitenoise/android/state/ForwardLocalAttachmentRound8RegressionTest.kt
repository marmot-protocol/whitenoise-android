package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSheetHost
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.share.applyLocalDirectChat
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 8 regressions covering dismissal during suspended verification, destination changes during
 * verification, live batch off-window caption edit rejection with native resource cleanup, recovery
 * after exhausted transient retries, non-resurrection of authoritative partial album misses, and
 * async start-failure surfacing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound8RegressionTest {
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

    /** Pressing Close while async verification is suspended cancels it synchronously before exit finishes. */
    @Test
    fun pressingCloseDuringSuspendedVerificationCancelsBeforeStartForward() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a1".repeat(32), "hello")
        val verifyStarted = AtomicBoolean(false)
        val verifyCancelled = AtomicBoolean(false)
        val releaseVerify = CompletableDeferred<Boolean>()
        val sheetOpen = mutableStateOf(true)
        composeRule.setContent {
            if (sheetOpen.value) {
                ForwardMessageSheet(
                    appState = conversation.appState,
                    payloads = listOf(payload),
                    sourceAccountRef = conversation.boundAccountRef,
                    originGroupIdHex = conversation.group.groupIdHex,
                    onDismiss = { sheetOpen.value = false },
                    restoredRequest = pendingRequest("close-during-verify", conversation, listOf(payload), "dest-a"),
                    verifySubmit = {
                        verifyStarted.set(true)
                        try {
                            releaseVerify.await()
                        } finally {
                            if (!releaseVerify.isCompleted) verifyCancelled.set(true)
                        }
                    },
                )
            }
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { verifyStarted.get() }
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { verifyCancelled.get() }
        releaseVerify.complete(true)
        composeRule.waitUntil(timeoutMillis = 5_000) { !sheetOpen.value }
        assertNull("forward must not start after user pressed Close", conversation.appState.forwarding.state.value)
    }

    /** Deselecting a recipient or opening the account switcher cancels suspended verification synchronously. */
    @Test
    fun changingRecipientDuringSuspendedVerificationCancelsStaleSubmission() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a", "dest-b"))
        addSecondaryAccount(conversation)
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a1".repeat(32), "hello")
        val attempts = AtomicInteger(0)
        val firstCancelled = AtomicBoolean(false)
        val secondCancelled = AtomicBoolean(false)
        val firstGate = CompletableDeferred<Boolean>()
        val secondGate = CompletableDeferred<Boolean>()
        composeRule.setContent {
            ForwardMessageSheet(
                appState = conversation.appState,
                payloads = listOf(payload),
                sourceAccountRef = conversation.boundAccountRef,
                originGroupIdHex = conversation.group.groupIdHex,
                onDismiss = {},
                restoredRequest = pendingRequest("change-dest-verify", conversation, listOf(payload), "dest-a"),
                verifySubmit = {
                    when (attempts.incrementAndGet()) {
                        1 -> awaitCancelledGate(firstGate, firstCancelled)
                        2 -> awaitCancelledGate(secondGate, secondCancelled)
                        else -> true
                    }
                },
            )
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { attempts.get() == 1 }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat.row.dest-b").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chat.row.dest-a").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { firstCancelled.get() }
        firstGate.complete(true)
        assertNull(conversation.appState.forwarding.state.value)

        composeRule.onNodeWithTag("chat.row.dest-b").performClick()
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { attempts.get() == 2 }
        composeRule.onNodeWithTag(FORWARD_CHAT_PICKER_ACCOUNT_ROW_TEST_TAG).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { secondCancelled.get() }
        secondGate.complete(true)
        assertNull(conversation.appState.forwarding.state.value)
    }

    /**
     * Live batch forwarding revalidates rows evicted before OR during suspended verification, clears rejected
     * selections so the batch cannot reopen, and disposes every native handle exactly once.
     */
    @Test
    fun liveBatchOffWindowCaptionEditIsRejectedOnConfirmWithNativeCleanup() {
        val offWindowId = "b8".repeat(32)
        val newlyEvictedId = "b9".repeat(32)
        val refA = locatorBackedPhoto("https://blossom.example/b8")
        val refB = locatorBackedPhoto("https://blossom.example/b9")
        val recordA = recordWithMedia(offWindowId, 2uL, refA, plaintext = "unchanged")
        val recordB = AtomicReference(recordWithMedia(newlyEvictedId, 3uL, refB, plaintext = "before"))
        val aLookupStarted = AtomicBoolean(false)
        val releaseALookup = CountDownLatch(1)
        val allocatedWindows = CopyOnWriteArrayList<ForwardTestMessageWindow>()
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordA, recordB.get()),
                onOpenMessageWindow = { id ->
                    when (id) {
                        offWindowId -> {
                            aLookupStarted.set(true)
                            releaseALookup.await(5, TimeUnit.SECONDS)
                            recordA
                        }
                        newlyEvictedId -> recordB.get()
                        else -> null
                    }
                },
                onWindowAllocated = { allocatedWindows += it },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val store = installStore(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountBatchObserverAndHost(conversation, selected, actionStates, timelineState)
        val payloads = selectBatchMediaRows(conversation, selected, actionStates, listOf(offWindowId, newlyEvictedId))

        evictFromControllerTimeline(conversation, timelineState, offWindowId)
        openAndConfirmBatchSnapshot(actionStates, payloads, "dest-a")
        composeRule.waitUntil(timeoutMillis = 5_000) { aLookupStarted.get() }
        evictFromControllerTimeline(conversation, timelineState, newlyEvictedId)
        recordB.set(editedRecord(newlyEvictedId, 3uL, refB, "edited mid-verify"))
        releaseALookup.countDown()

        composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
        assertNull(conversation.appState.forwarding.state.value)
        assertFalse(actionStates.retainedOffWindowMediaByMessage.containsKey(newlyEvictedId))
        assertNull(selected[newlyEvictedId]?.action?.forwardPayload)
        assertNull(store.current)
        assertEquals(2, allocatedWindows.size)
        allocatedWindows.forEach { window ->
            assertEquals(1, window.cancelCount.get())
            assertEquals(1, window.closeCount.get())
            assertEquals(1, window.draftRevision.destroyCount.get())
        }
    }

    /** Exhausted transient off-window lookup failures recover automatically while mounted without any cache bump. */
    @Test
    fun exhaustedTransientOffWindowRetriesRecoverAutomaticallyWithoutCacheBump() {
        val offWindowId = "c9".repeat(32)
        val locatorRef = locatorBackedPhoto("https://blossom.example/c9")
        val record = recordWithMedia(offWindowId, 1uL, locatorRef, plaintext = "ready")
        val shouldFail = AtomicBoolean(true)
        val lookupCalls = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                onOpenMessageWindow = { id ->
                    lookupCalls.incrementAndGet()
                    if (shouldFail.get()) throw IOException("transient mdk busy")
                    record.takeIf { it.messageIdHex == id }
                },
            ) { emptyList() }
        val store = installStore(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val payload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = offWindowId,
                caption = "ready",
                attachments = listOf(ForwardAttachmentSource(0, locatorRef)),
            )
        store.save(pendingRequest("recover-off-window", conversation, listOf(payload), "dest-a"))
        val initialRevision = conversation.appState.mediaCacheRevision.value

        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 50L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { lookupCalls.get() >= 1 + FORWARD_INDETERMINATE_RETRY_LIMIT }
        assertFalse("confirm must stay disabled while off-window lookup is indeterminate", isConfirmEnabled())
        assertNotNull("persisted request must survive exhausted transient lookups", store.current)

        shouldFail.set(false)
        awaitConfirmEnabled()
        assertEquals(initialRevision, conversation.appState.mediaCacheRevision.value)
        assertNotNull(store.current)
    }

    /** An authoritative partial album miss cannot be resurrected by a subsequent transient periodic refresh error. */
    @Test
    fun authoritativePartialAlbumMissCannotBeResurrectedByTransientBatchRefresh() {
        val albumId = "d2".repeat(32)
        val ref0 = FORWARD_TEST_LOCATORLESS_PHOTO
        val ref1 =
            FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                ciphertextSha256 = "f6".repeat(32),
                plaintextSha256 = "f7".repeat(32),
                fileName = "album-1.png",
            )
        val albumRecord =
            timelineRecord(albumId, 3uL, plaintext = "").copy(
                tags = listOf(MessageTagFfi(listOf("imeta")), MessageTagFfi(listOf("imeta"))),
                media = MessageAttachments.acceptedOutcomes(listOf(ref0, ref1)),
                sourceEpoch = ref0.sourceEpoch,
            )
        val mode = AtomicInteger(0) // 0 = both available, 1 = slot 1 evicted, 2 = transient failure
        val failedAfterEviction = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(albumRecord),
            ) { targets ->
                when (mode.get()) {
                    0 -> targets.map { localAssetFixture("slot-${it.attachmentIndex}", 256uL) }
                    1 ->
                        targets.map { target ->
                            if (target.attachmentIndex == 0u) {
                                localAssetFixture("slot-0", 256uL)
                            } else {
                                localAssetFixture(null, 0uL)
                            }
                        }
                    else -> {
                        failedAfterEviction.incrementAndGet()
                        throw IOException("transient native error")
                    }
                }
            }
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountBatchObserverAndHost(conversation, selected, actionStates, timelineState, freshnessIntervalMs = 50L)

        composeRule.runOnIdle {
            selected[albumId] = projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(albumId)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { selected[albumId]?.action?.forwardPayload != null }
        val albumPayload = requireNotNull(selected[albumId]?.action?.forwardPayload as? ForwardMessagePayload.Media)

        mode.set(1)
        composeRule.waitUntil(timeoutMillis = 5_000) { selected[albumId]?.action?.forwardPayload == null }

        mode.set(2)
        composeRule.waitUntil(timeoutMillis = 5_000) { failedAfterEviction.get() >= 3 }
        composeRule.waitForIdle()
        assertNull(
            "transient refresh error must never resurrect evicted album slot 1",
            selected[albumId]?.action?.forwardPayload,
        )
        assertFalse(canSubmitBatchForward(listOf(albumPayload), conversation, actionStates))
    }

    /** When async verification passes but `startForward` rejects, the picker shows the failure message. */
    @Test
    fun asyncStartForwardRejectionDisplaysFailureMessageAndKeepsPickerOpen() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val accountRef = requireNotNull(conversation.boundAccountRef)
        // Occupy the single forwarding session so a second start() returns false.
        val existing = ForwardMessagePayload.Text(conversation.group.groupIdHex, "e1".repeat(32), "existing")
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "e2".repeat(32), "second")
        composeRule.setContent {
            ForwardMessageSheet(
                appState = conversation.appState,
                payloads = listOf(payload),
                sourceAccountRef = accountRef,
                originGroupIdHex = conversation.group.groupIdHex,
                onDismiss = {},
                restoredRequest = pendingRequest("async-start-rejected", conversation, listOf(payload), "dest-a"),
                verifySubmit = {
                    assertTrue(
                        conversation.appState.forwarding.start(
                            targetGroupIds = listOf("dest-a"),
                            messages = listOf(existing),
                            sourceAccountRef = accountRef,
                            destinationAccountRef = accountRef,
                        ),
                    )
                    true
                },
            )
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        val expectedText = ApplicationProvider.getApplicationContext<Context>().getString(R.string.forward_start_failed)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule.onNodeWithText(expectedText).assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("forward.title").assertIsDisplayed()
    }

    /** Adds a second signed-in signing account so the forward picker enables its multi-account switcher button. */
    private fun addSecondaryAccount(conversation: ConversationController) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("accountInventory")
        field.isAccessible = true
        val inventory = field.get(conversation.appState) as AccountInventory
        inventory.accounts = inventory.accounts + testAccount("acct-secondary", "bb".repeat(32))
    }

    /** Builds an edited timeline media record with updated [plaintext]. */
    private fun editedRecord(
        id: String,
        timestamp: ULong,
        reference: MediaAttachmentReferenceFfi,
        plaintext: String,
    ): TimelineMessageRecordFfi =
        recordWithMedia(id, timestamp, reference, plaintext = plaintext).copy(
            edit = TimelineEditSummaryFfi(1uL, "edit-$id", 30uL),
        )

    /** Selects [messageIds] in [selected] and waits for the observer to retain every media payload off-window. */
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
            messageIds.all(actionStates.retainedOffWindowMediaByMessage::containsKey)
        }
        return entries.map { (_, sel) -> requireNotNull(sel.action.forwardPayload as? ForwardMessagePayload.Media) }
    }

    /** Opens the batch forward picker for [payloads], selects [destGroupId], and taps Confirm. */
    private fun openAndConfirmBatchSnapshot(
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
        composeRule.onNodeWithTag("forward.confirm").performClick()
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

    /** Mounts the real batch selection observer and [BatchForwardSheetHost] with reactive timeline state. */
    private fun mountBatchObserverAndHost(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        timelineState: androidx.compose.runtime.MutableState<List<TimelineMessage>>,
        freshnessIntervalMs: Long = 60_000L,
    ) {
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val rows = timelineState.value
            val selectable = projectSelectableMessages(rows, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(rows, lazyOf(selectable))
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

    /** Removes [messageIdHex] from both `controller.timeline` and [timelineState] to simulate window eviction. */
    private fun evictFromControllerTimeline(
        conversation: ConversationController,
        timelineState: androidx.compose.runtime.MutableState<List<TimelineMessage>>,
        messageIdHex: String,
    ) {
        composeRule.runOnIdle {
            val updated = conversation.timeline.filterNot { it.record.messageIdHex == messageIdHex }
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
        val accountRef = requireNotNull(conversation.boundAccountRef)
        conversation.appState.liveSubscriptionOverrides.chatList = completeRetainedChatList()
        conversation.appState.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(revision = 0uL, users = emptyList()),
            accountRef,
        )
        val chats = ChatsController(conversation.appState, accountRef) { _, _ -> emptyList() }
        groupIds.forEachIndexed { idx, groupId ->
            chats.applyLocalDirectChat(groupId, ConversationTimelineTestIds.ACCOUNT_ID, "${22 + idx}".repeat(32))
        }
        conversation.appState.attachChatsController(chats)
        chatsControllers += chats
    }

    /** Installs a main-immediate in-memory store for deterministic pending-forward assertions. */
    private fun installStore(conversation: ConversationController): Round8ForwardStore {
        val store = Round8ForwardStore()
        conversation.appState.forwardRequestPersistence.override(
            SerializedPendingForwardRequestStore(store, ioDispatcher = Dispatchers.Main.immediate),
        )
        return store
    }

    /** Minimal in-memory [PendingForwardRequestStore] for Round 8 regression assertions. */
    private class Round8ForwardStore : PendingForwardRequestStore {
        @Volatile var current: PendingForwardRequest? = null

        /** Stores [request] as the single active pending entry. */
        override fun save(request: PendingForwardRequest): Boolean {
            current = request
            return true
        }

        /** Returns the currently stored entry. */
        override fun load(): PendingForwardRequest? = current

        /** Clears the stored entry when its id matches [requestId]. */
        override fun remove(requestId: String) {
            if (current?.requestId == requestId) current = null
        }

        /** Clears the stored entry unconditionally. */
        override fun clear() {
            current = null
        }
    }

    /** Waits until the picker's confirm button is enabled. */
    private fun awaitConfirmEnabled() {
        composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }
    }

    /** True when the picker's confirm button is currently enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)

    /** Builds a Blossom locator-backed photo reference for off-window tests. */
    private fun locatorBackedPhoto(url: String): MediaAttachmentReferenceFfi =
        FORWARD_TEST_LOCATORLESS_PHOTO.copy(locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = url)))

    /** Builds a timeline record carrying one accepted media reference and optional caption. */
    private fun recordWithMedia(
        id: String,
        timestamp: ULong,
        reference: MediaAttachmentReferenceFfi,
        plaintext: String = "",
    ): TimelineMessageRecordFfi =
        timelineRecord(id, timestamp, plaintext = plaintext).copy(
            tags = listOf(MessageTagFfi(listOf("imeta"))),
            media = MessageAttachments.acceptedOutcomes(listOf(reference)),
            sourceEpoch = reference.sourceEpoch,
        )

    /** Builds a pending forward request pre-targeted at [groupId]. */
    private fun pendingRequest(
        requestId: String,
        conversation: ConversationController,
        payloads: List<ForwardMessagePayload>,
        groupId: String,
    ): PendingForwardRequest =
        PendingForwardRequest(
            requestId = requestId,
            sourceAccountRef = requireNotNull(conversation.boundAccountRef),
            originGroupIdHex = conversation.group.groupIdHex,
            payloads = payloads,
            destinationAccountRef = requireNotNull(conversation.boundAccountRef),
            selectedGroupIds = listOf(groupId),
        )
}
