package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSheetHost
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardSheetSubmitCoordinator
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.share.applyLocalDirectChat
import dev.ipf.whitenoise.android.ui.share.completeRetainedChatList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 6 regressions covering off-window restored media lookup, LosingBranch invalidation before
 * pagination eviction, bounded retry on transient native probe failures, mounted Keep media eviction
 * and pre-submit verification, slot pruning on deselection, single-scan off-window history resolution,
 * and persisted payload ordering prior to behavioral batch dismissal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound6RegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.appState.attachChatsController(null)
            controller.onCleared()
        }
        controllers.clear()
        chatsControllers.forEach(ChatsController::onCleared)
        chatsControllers.clear()
    }

    /** Restoring two locator-backed media messages absent from the loaded timeline validates both via MDK lookup. */
    @Test
    fun restoredOffWindowMediaValidatesViaMdkWithoutExistingInTimelineAndDiscardsWhenAbsent() {
        val oldIdA = "a1".repeat(32)
        val oldIdB = "a2".repeat(32)
        val locatorRef = locatorBackedPhoto("https://blossom.example/a1")
        val storedRows =
            listOf(
                recordWithMedia(oldIdA, 1uL, locatorRef),
                recordWithMedia(oldIdB, 2uL, locatorRef),
                timelineRecord(FORWARD_TEST_MEDIA_ID, 3uL, plaintext = ""),
            )
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                onTimelineMessages = { query -> serveCursorPage(storedRows, query) },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val store = installInMemoryForwardStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val payloadA = mediaPayload(conversation, oldIdA, locatorRef)
        val payloadB = mediaPayload(conversation, oldIdB, locatorRef)
        val request = pendingRequest("off-window-two-row-restore", conversation, listOf(payloadA, payloadB))
        store.save(request)
        assertTrue(conversation.timeline.none { it.record.messageIdHex == oldIdA || it.record.messageIdHex == oldIdB })

        val restoreMountKey = mutableStateOf(0)
        composeRule.setContent {
            key(restoreMountKey.value) { RestoredForwardRequestHost(conversation.appState, conversation) }
        }
        awaitConfirmEnabled()
        assertEquals(request.requestId, store.current?.requestId)

        val missingRequest =
            request.copy(
                requestId = "off-window-missing-restore",
                payloads = listOf(payloadA.copy(sourceMessageIdHex = "a9".repeat(32))),
            )
        store.save(missingRequest)
        composeRule.runOnIdle {
            restoreMountKey.value += 1
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
    }

    /** Visible LosingBranch invalidation followed by real timeline eviction must never resurrect retained media. */
    @Test
    fun visibleInvalidationFollowedByTimelineEvictionCannotResurrectBatchMedia() {
        val locatorRef = locatorBackedPhoto("https://blossom.example/photo")
        val targetId = "b9".repeat(32)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(recordWithMedia(targetId, 2uL, locatorRef)),
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val timelineState = mutableStateOf(conversation.timeline)
        mountBatchObserver(conversation, selected, actionStates, timelineState)
        val selectedTarget =
            projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(targetId)
        assertNotNull(
            "locator-backed media row must be forward-eligible before eviction",
            selectedTarget.action.forwardPayload,
        )
        composeRule.runOnIdle {
            selected[targetId] = selectedTarget
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            actionStates.retainedOffWindowMediaByMessage.containsKey(targetId)
        }

        val invalidatedItem =
            conversation.timeline
                .first { it.record.messageIdHex == targetId }
                .let { it.copy(projected = it.projected?.copy(invalidationStatus = "LosingBranch")) }
        updateTimeline(conversation, timelineState) { rows ->
            rows.map { if (it.record.messageIdHex == targetId) invalidatedItem else it }
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            !actionStates.retainedOffWindowMediaByMessage.containsKey(targetId)
        }

        updateTimeline(conversation, timelineState) { rows -> rows.filterNot { it.record.messageIdHex == targetId } }
        composeRule.waitForIdle()
        assertFalse(actionStates.retainedOffWindowMediaByMessage.containsKey(targetId))
        assertTrue(selected[targetId]?.action?.forwardPayload == null)
        assertFalse(
            canSubmitBatchForward(listOf(mediaPayload(conversation, targetId, locatorRef)), conversation, actionStates),
        )
    }

    /** Transient native probe failure preserves open restored picker and recovers without cache bumps. */
    @Test
    fun transientProbeFailureRecoversAutomaticallyWithoutSyntheticCacheBump() {
        val attempts = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                if (attempts.incrementAndGet() == 1) throw IOException("transient busy")
                targets.map { localAssetFixture("recovered", 512uL) }
            }
        val initialRevision = conversation.appState.mediaCacheRevision.value
        val store = installInMemoryForwardStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val payload = mediaPayload(conversation, FORWARD_TEST_MEDIA_ID, FORWARD_TEST_LOCATORLESS_PHOTO)
        val request = pendingRequest("auto-retry-restore", conversation, listOf(payload))
        store.save(request)

        composeRule.setContent { RestoredForwardRequestHost(conversation.appState, conversation) }
        composeRule.waitUntil(timeoutMillis = 5_000) { attempts.get() >= 2 && isConfirmEnabled() }
        assertEquals(initialRevision, conversation.appState.mediaCacheRevision.value)
        assertEquals(request.requestId, store.current?.requestId)
    }

    /** Mounted native-only eviction revokes eligibility, captured callbacks and pre-submit confirmation. */
    @Test
    fun mountedNativeOnlyEvictionRevokesEligibilityAndCapturedCallbackWithoutCacheBump() {
        val retained = AtomicBoolean(true)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                if (retained.get()) {
                    targets.map { localAssetFixture("retained", 512uL) }
                } else {
                    targets.map { localAssetFixture(null, 0uL) }
                }
            }
        val bubbleAvailRef = AtomicReference<MessageBubbleForwardAvailability?>()
        val viewerEligRef = AtomicReference<ForwardEligibility?>()
        val initialRevision = conversation.appState.mediaCacheRevision.value
        mountFreshnessSurfaces(conversation, bubbleAvailRef, viewerEligRef)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            bubbleAvailRef.get()?.eligibility?.value is ForwardEligibility.Eligible &&
                viewerEligRef.get() is ForwardEligibility.Eligible
        }
        val surfaces = MessageBubbleSurfaceState(MessageReportRegistry(), "bubble-key")
        val payload = (bubbleAvailRef.get()!!.eligibility.value as ForwardEligibility.Eligible).payload
        surfaces.forwardSnapshot = payload
        surfaces.forwardSheetOpen = true
        val capturedCanConfirm =
            bubbleAvailRef
                .get()!!
                .overlayState(isActionMenuOpen = false, surfaces = surfaces, deleted = false)
                .canConfirm
        assertTrue(capturedCanConfirm())

        retained.set(false)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            bubbleAvailRef.get()?.eligibility?.value is ForwardEligibility.Blocked &&
                viewerEligRef.get() is ForwardEligibility.Blocked
        }
        assertEquals(initialRevision, conversation.appState.mediaCacheRevision.value)
        assertFalse("captured confirm callback must fail closed after mounted eviction", capturedCanConfirm())
        assertPreSubmitBlocksEvictedNativePayload(conversation, payload as ForwardMessagePayload.Media)
    }

    /** Off-window album uses one native history scan to resolve all slots with real source ids. */
    @Test
    fun offWindowAlbumResolvesTargetsInSingleNativeHistoryScan() =
        runBlocking {
            val historyPages = AtomicInteger(0)
            val offWindowId = "d7".repeat(32)
            val offWindowSource = "e8".repeat(32)
            val historyEntries =
                (0..2).map { index ->
                    val ref =
                        FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                            ciphertextSha256 = "f$index".repeat(32),
                            plaintextSha256 = "c$index".repeat(32),
                            fileName = "album-$index.png",
                        )
                    AttachmentEntryFfi(
                        messageIdHex = offWindowId,
                        sourceMessageIdHex = offWindowSource,
                        sender = "sender",
                        timelineAt = 1uL,
                        receivedAt = 1uL,
                        sourceEpoch = 1uL,
                        role = AttachmentRoleFfi.SHARED,
                        category = AttachmentCategoryFfi.IMAGE,
                        attachment = MediaAttachmentOutcomeFfi.Accepted(index.toUInt(), ref),
                    )
                }
            val conversation =
                createForwardLocalProbeController(
                    controllers = controllers,
                    onAttachmentHistoryPage = {
                        historyPages.incrementAndGet()
                        AttachmentPageReadFfi.Page(
                            AttachmentPageFfi(historyEntries, allocateForwardTestAttachmentVersion(), null, false),
                        )
                    },
                ) { targets ->
                    targets.map { target ->
                        assertEquals(offWindowSource, target.sourceMessageIdHex)
                        localAssetFixture("album-${target.attachmentIndex}", 256uL)
                    }
                }
            val slots = (0..2).map { ForwardLocalAttachmentSlot(offWindowId, it) }
            val outcome = conversation.resolveLocalForwardAttachmentSlotsWithStatus(slots)
            assertTrue(outcome.authoritative)
            assertEquals(slots.toSet(), outcome.available)
            assertEquals("off-window album must scan attachment history once", 1, historyPages.get())
        }

    /** Batch dismissal verifies persisted payload order before closing and prunes settledNativeSlots. */
    @Test
    fun batchDismissalVerifiesPersistedPayloadOrderAndPrunesSettledSlots() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained", 128uL) }
            }
        val store = installInMemoryForwardStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val expectedPayloads =
            listOf(
                ForwardMessagePayload.Text(conversation.group.groupIdHex, "m1", "first"),
                ForwardMessagePayload.Text(conversation.group.groupIdHex, "m2", "second"),
            )
        mountBatchObserver(
            conversation,
            selected,
            actionStates,
            mutableStateOf(conversation.timeline),
            mountSheet = true,
        )
        composeRule.runOnIdle {
            selected[FORWARD_TEST_MEDIA_ID] =
                projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(FORWARD_TEST_MEDIA_ID)
            actionStates.settledNativeSlots[ForwardLocalAttachmentSlot(FORWARD_TEST_MEDIA_ID, 0)] =
                ForwardNativeSlotVerdict(
                    conversation.boundAccountRef,
                    conversation.appState.runtimeGeneration,
                    conversation.appState.mediaCacheRevision.value,
                    available = true,
                    authoritative = true,
                )
            actionStates.forwardSnapshot.value = expectedPayloads
            Snapshot.sendApplyNotifications()
        }
        composeRule.onNodeWithContentDescription("Close").assertExists()
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current?.payloads == expectedPayloads }
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            actionStates.forwardSnapshot.value == null &&
                selected.isEmpty() &&
                actionStates.settledNativeSlots.isEmpty() &&
                store.current == null
        }
        assertNotNull(conversation.boundAccountRef)
    }

    private fun mountBatchObserver(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        timelineState: MutableState<List<TimelineMessage>>,
        mountSheet: Boolean = false,
    ) {
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val rows = timelineState.value
            val selectable = projectSelectableMessages(rows, conversation, eligibilityNowSeconds = 10uL)
            val index = ConversationTimelineSelectionIndex(rows, lazyOf(selectable))
            LaunchedEffect(rows) {
                observeBatchSelectionCache(
                    controller = conversation,
                    selectedMessages = selected,
                    timeline = index,
                    pendingTimelineRemovedMessageIds = emptySet(),
                    eligibilityNowSeconds = 10uL,
                    mediaCacheRevisionState = revisionState,
                    actionStates = actionStates,
                )
            }
            if (mountSheet) {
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
    }

    private fun mountFreshnessSurfaces(
        conversation: ConversationController,
        bubbleAvailRef: AtomicReference<MessageBubbleForwardAvailability?>,
        viewerEligRef: AtomicReference<ForwardEligibility?>,
    ) {
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == FORWARD_TEST_MEDIA_ID }
        val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
        val viewerPage =
            MediaViewerPage(
                messageIdHex = FORWARD_TEST_MEDIA_ID,
                attachmentIndex = 0,
                reference = FORWARD_TEST_LOCATORLESS_PHOTO,
                mine = false,
                sender = mediaItem.record.sender,
                recordedAt = mediaItem.record.recordedAt,
                groupIdHex = conversation.group.groupIdHex,
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 100L) {
                bubbleAvailRef.set(
                    rememberMessageBubbleForwardAvailability(
                        item = mediaItem,
                        editState = null,
                        deleted = false,
                        invalidated = false,
                        persistedFailure = false,
                        attachments = attachments,
                        controller = conversation,
                        appState = conversation.appState,
                    ),
                )
                val viewerActions = rememberMediaViewerForwardActions(conversation, conversation.appState)
                viewerEligRef.set(viewerActions.eligibility(viewerPage))
            }
        }
    }

    private fun assertPreSubmitBlocksEvictedNativePayload(
        conversation: ConversationController,
        payload: ForwardMessagePayload.Media,
    ) {
        val verifyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator =
                ForwardSheetSubmitCoordinator(
                    scope = verifyScope,
                    appState = conversation.appState,
                    requestId = "pre-submit-evicted",
                    sourceAccountRef = conversation.boundAccountRef,
                    payloads = listOf(payload),
                    canSubmit = { true },
                    verifySubmit = {
                        val outcome =
                            conversation.resolveLocalForwardAttachmentSlotsWithStatus(payload.localForwardSlots())
                        outcome.authoritative && outcome.available.isNotEmpty()
                    },
                    onDismiss = {},
                )
            assertTrue(coordinator.onForward(requireNotNull(conversation.boundAccountRef), listOf("dest"), emptyMap()))
            awaitConversationCondition { !coordinator.verifying }
            assertNull(conversation.appState.forwarding.state.value)
        } finally {
            verifyScope.cancel()
        }
    }

    /** Attaches a destination [ChatsController] with `dest-group` so the real forward picker can enable confirm. */
    private fun attachDestinationChat(conversation: ConversationController) {
        val accountRef = requireNotNull(conversation.boundAccountRef)
        conversation.appState.liveSubscriptionOverrides.chatList = completeRetainedChatList()
        conversation.appState.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(revision = 0uL, users = emptyList()),
            accountRef,
        )
        val chats = ChatsController(conversation.appState, accountRef) { _, _ -> emptyList() }
        chats.applyLocalDirectChat("dest-group", ConversationTimelineTestIds.ACCOUNT_ID, "22".repeat(32))
        conversation.appState.attachChatsController(chats)
        chatsControllers += chats
    }

    /** Installs an in-memory pending-forward persistence store for deterministic assertions without Keystore. */
    private fun installInMemoryForwardStore(conversation: ConversationController): Round6ForwardStore {
        val store = Round6ForwardStore()
        conversation.appState.forwardRequestPersistence.override(
            SerializedPendingForwardRequestStore(store, ioDispatcher = Dispatchers.Main.immediate),
        )
        return store
    }

    /** Minimal in-memory [PendingForwardRequestStore] for Round 6 persistence assertions. */
    private class Round6ForwardStore : PendingForwardRequestStore {
        @Volatile var current: PendingForwardRequest? = null

        override fun save(request: PendingForwardRequest): Boolean {
            current = request
            return true
        }

        override fun load(): PendingForwardRequest? = current

        override fun remove(requestId: String) {
            if (current?.requestId == requestId) current = null
        }

        override fun clear() {
            current = null
        }
    }

    private fun updateTimeline(
        conversation: ConversationController,
        timelineState: MutableState<List<TimelineMessage>>,
        transform: (List<TimelineMessage>) -> List<TimelineMessage>,
    ) {
        composeRule.runOnIdle {
            val updated = transform(conversation.timeline)
            conversation.timeline = updated
            timelineState.value = updated
            Snapshot.sendApplyNotifications()
        }
    }

    private fun awaitConfirmEnabled() {
        composeRule.waitUntil(timeoutMillis = 5_000) { isConfirmEnabled() }
    }

    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)

    private fun locatorBackedPhoto(url: String): MediaAttachmentReferenceFfi =
        FORWARD_TEST_LOCATORLESS_PHOTO.copy(locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = url)))

    private fun recordWithMedia(
        id: String,
        timestamp: ULong,
        reference: MediaAttachmentReferenceFfi,
    ): TimelineMessageRecordFfi =
        timelineRecord(id, timestamp, plaintext = "").copy(
            tags = listOf(MessageTagFfi(listOf("imeta"))),
            media = MessageAttachments.acceptedOutcomes(listOf(reference)),
            sourceEpoch = reference.sourceEpoch,
        )

    private fun mediaPayload(
        conversation: ConversationController,
        messageIdHex: String,
        reference: MediaAttachmentReferenceFfi,
    ): ForwardMessagePayload.Media =
        ForwardMessagePayload.Media(
            sourceGroupIdHex = conversation.group.groupIdHex,
            sourceMessageIdHex = messageIdHex,
            caption = null,
            attachments = listOf(ForwardAttachmentSource(0, reference)),
        )

    private fun pendingRequest(
        requestId: String,
        conversation: ConversationController,
        payloads: List<ForwardMessagePayload>,
    ): PendingForwardRequest =
        PendingForwardRequest(
            requestId = requestId,
            sourceAccountRef = requireNotNull(conversation.boundAccountRef),
            originGroupIdHex = conversation.group.groupIdHex,
            payloads = payloads,
            destinationAccountRef = requireNotNull(conversation.boundAccountRef),
            selectedGroupIds = listOf("dest-group"),
        )

    /** Serves indexed Before/After/head cursor pages over [rows] ordered oldest-to-newest. */
    private fun serveCursorPage(
        rows: List<TimelineMessageRecordFfi>,
        query: TimelineMessageQueryFfi,
    ): TimelinePageFfi {
        val beforeId = query.beforeMessageId
        val afterId = query.afterMessageId
        val selected =
            when {
                beforeId != null -> {
                    val idx = rows.indexOfFirst { it.messageIdHex.equals(beforeId, ignoreCase = true) }
                    if (idx > 0) listOf(rows[idx - 1]) else emptyList()
                }
                afterId != null -> {
                    val idx = rows.indexOfFirst { it.messageIdHex.equals(afterId, ignoreCase = true) }
                    if (idx in 0 until rows.lastIndex) listOf(rows[idx + 1]) else emptyList()
                }
                else -> rows.lastOrNull()?.let(::listOf).orEmpty()
            }
        return timelinePage(*selected.toTypedArray())
    }
}
