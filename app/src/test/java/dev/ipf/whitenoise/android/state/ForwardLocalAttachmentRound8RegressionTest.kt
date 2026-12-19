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
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.share.applyLocalDirectChat
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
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
        }
        controllers.clear()
        chatsControllers.forEach(ChatsController::onCleared)
        chatsControllers.clear()
        cleanupForwardProbeTempDirs()
    }

    /** Pressing Close while async verification is suspended cancels it immediately so forward never starts. */
    @Test
    fun pressingCloseDuringSuspendedVerificationCancelsBeforeStartForward() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a1".repeat(32), "hello")
        val verifyStarted = AtomicBoolean(false)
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
                        releaseVerify.await()
                    },
                )
            }
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { verifyStarted.get() }
        composeRule.onNodeWithContentDescription("Close").performClick()
        releaseVerify.complete(true)
        composeRule.waitUntil(timeoutMillis = 5_000) { !sheetOpen.value }
        assertNull("forward must not start after user pressed Close", conversation.appState.forwarding.state.value)
    }

    /** Changing recipients while verification is suspended cancels stale targets and sends only to the new one. */
    @Test
    fun changingRecipientDuringSuspendedVerificationCancelsStaleSubmission() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        attachDestinationChats(conversation, listOf("dest-a", "dest-b"))
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "a1".repeat(32), "hello")
        val attempts = AtomicInteger(0)
        val firstGate = CompletableDeferred<Boolean>()
        val sheetOpen = mutableStateOf(true)
        composeRule.setContent {
            if (sheetOpen.value) {
                ForwardMessageSheet(
                    appState = conversation.appState,
                    payloads = listOf(payload),
                    sourceAccountRef = conversation.boundAccountRef,
                    originGroupIdHex = conversation.group.groupIdHex,
                    onDismiss = { sheetOpen.value = false },
                    restoredRequest = pendingRequest("change-dest-verify", conversation, listOf(payload), "dest-a"),
                    verifySubmit = {
                        if (attempts.incrementAndGet() == 1) firstGate.await() else true
                    },
                )
            }
        }
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { attempts.get() == 1 }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat.row.dest-b").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chat.row.dest-a").performClick()
        composeRule.onNodeWithTag("chat.row.dest-b").performClick()
        firstGate.complete(true)
        awaitConfirmEnabled()
        assertNull(
            "stale dest-a submission must not start after selection changed",
            conversation.appState.forwarding.state.value,
        )

        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { conversation.appState.forwarding.state.value != null }
        val started = requireNotNull(conversation.appState.forwarding.state.value)
        assertEquals(listOf("dest-b"), started.targets.map { it.groupIdHex })
    }

    /** Live batch forwarding rejects an off-window caption edit on confirm and disposes all native handles once. */
    @Test
    fun liveBatchOffWindowCaptionEditIsRejectedOnConfirmWithNativeCleanup() {
        val targetId = "b8".repeat(32)
        val locatorRef = locatorBackedPhoto("https://blossom.example/b8")
        val recordRef = AtomicReference(recordWithMedia(targetId, 2uL, locatorRef, plaintext = "before"))
        val allocatedWindows = CopyOnWriteArrayList<ForwardTestMessageWindow>()
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordRef.get()),
                onOpenMessageWindow = { id -> recordRef.get().takeIf { it.messageIdHex == id } },
                onWindowAllocated = { allocatedWindows += it },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val store = installStore(conversation)
        attachDestinationChats(conversation, listOf("dest-a"))
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountBatchObserverAndHost(conversation, selected, actionStates, timelineState)

        val initialSelection = projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(targetId)
        val mediaPayload = requireNotNull(initialSelection.action.forwardPayload as? ForwardMessagePayload.Media)
        composeRule.runOnIdle {
            selected[targetId] = initialSelection
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            actionStates.retainedOffWindowMediaByMessage.containsKey(targetId)
        }

        // Evict the selected row from the controller's bounded window and edit its caption in MDK.
        evictFromControllerTimeline(conversation, timelineState, targetId)
        recordRef.set(
            recordWithMedia(targetId, 2uL, locatorRef, plaintext = "edited off-window").copy(
                edit = TimelineEditSummaryFfi(1uL, "edit-b8", 30uL),
            ),
        )
        composeRule.runOnIdle {
            actionStates.forwardSnapshot.value = listOf(mediaPayload)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("chat.row.dest-a").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("chat.row.dest-a").performClick()
        awaitConfirmEnabled()
        composeRule.onNodeWithTag("forward.confirm").performClick()

        composeRule.waitUntil(timeoutMillis = 5_000) { actionStates.forwardSnapshot.value == null }
        assertNull(
            "edited off-window batch photo must never start forwarding",
            conversation.appState.forwarding.state.value,
        )
        assertFalse(actionStates.retainedOffWindowMediaByMessage.containsKey(targetId))
        assertNull(store.current)
        assertEquals(1, allocatedWindows.size)
        val window = allocatedWindows.single()
        assertEquals(1, window.cancelCount.get())
        assertEquals(1, window.closeCount.get())
        assertEquals(1, window.draftRevision.destroyCount.get())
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

        mode.set(1)
        composeRule.waitUntil(timeoutMillis = 5_000) { selected[albumId]?.action?.forwardPayload == null }

        mode.set(2)
        composeRule.waitUntil(timeoutMillis = 5_000) { failedAfterEviction.get() >= 3 }
        composeRule.waitForIdle()
        assertNull(
            "transient refresh error must never resurrect evicted album slot 1",
            selected[albumId]?.action?.forwardPayload,
        )
        assertFalse(canSubmitBatchForward(emptyList(), conversation, actionStates))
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
