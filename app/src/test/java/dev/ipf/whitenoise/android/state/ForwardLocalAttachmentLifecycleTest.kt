package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSheetHost
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSnapshotEffect
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchDeleteStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.batchForwardSnapshotFor
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.retireInvalidBubbleForward
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle boundary regressions for locator-less native-retained forward flows: first host-to-native handoff,
 * mixed pending-text batch confirmation, caption-edit retirement and persistence cleanup, off-window per-slot
 * settlement, restored picker gating, and native-only availability updates.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()

    /** Releases any started controller subscriptions and background jobs after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
    }

    /** First L1 trim while native retains an attachment keeps an open batch picker visible and gates confirm. */
    @Test
    fun firstHostToNativeTrimHandoffKeepsOpenBatchPickerVisibleAndGatesConfirmation() {
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val started = AtomicReference<CompletableDeferred<Unit>?>(null)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                started.get()?.complete(Unit)
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val account = requireNotNull(conversation.boundAccountRef)
        val key = mediaCacheKey(account, conversation.group.groupIdHex, MEDIA_ID, 0)
        conversation.appState.cacheMediaPlaintext(key, byteArrayOf(1, 2, 3))

        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val initial = selectionFor(conversation.timeline.single(), conversation)
        val openingPayload = requireNotNull(initial.action.forwardPayload)
        selected[MEDIA_ID] = initial
        actionStates.forwardSnapshot.value = listOf(openingPayload)
        mountBatchHandoffHost(conversation, selected, actionStates)
        composeRule.waitForIdle()
        assertNotNull(actionStates.forwardSnapshot.value)

        val pause = CompletableDeferred<Unit>()
        val probeStarted = CompletableDeferred<Unit>()
        gate.set(pause)
        started.set(probeStarted)
        composeRule.runOnIdle {
            conversation.appState.removeMediaMemoryCacheEntry(key)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { probeStarted.isCompleted && actionStates.forwardProbeInFlight.value }
        composeRule.runOnIdle {
            assertEquals(listOf(openingPayload), actionStates.forwardSnapshot.value)
            assertFalse(canSubmitBatchForward(listOf(openingPayload), conversation, actionStates))
        }
        gate.set(null)
        started.set(null)
        pause.complete(Unit)
        composeRule.waitUntil(5_000) { !actionStates.forwardProbeInFlight.value }
        assertEquals(listOf(openingPayload), actionStates.forwardSnapshot.value)
        assertTrue(canSubmitBatchForward(listOf(openingPayload), conversation, actionStates))
    }

    /** A mixed batch with committed + pending text stays confirmable even after the pending text drops out. */
    @Test
    fun mixedBatchPendingTextSnapshotRemainsConfirmableAfterPendingReconcilesAway() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        val actionStates = ConversationBatchActionStates()
        val committed = ForwardMessagePayload.Text(conversation.group.groupIdHex, "m-committed", "hello")
        val pending = ForwardMessagePayload.Text(conversation.group.groupIdHex, "tmp-pending", "world")
        val opened = listOf(committed, pending)
        assertEquals(opened, batchForwardSnapshotFor(opened, listOf(committed)))
        assertTrue(canSubmitBatchForward(opened, conversation, actionStates))
    }

    /** Caption edits immediately retire an open bubble media picker and discard its persisted entry. */
    @Test
    fun captionEditRetiresBubblePickerAndDiscardsPersistedRequest() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val persistenceStore = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(persistenceStore))
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
        val editState = mutableStateOf<EditState?>(null)
        val availabilityRef = AtomicReference<MessageBubbleForwardAvailability?>(null)
        val surfaces = MessageBubbleSurfaceState(MessageReportRegistry(), "key")
        composeRule.setContent {
            availabilityRef.set(
                rememberMessageBubbleForwardAvailability(
                    item = mediaItem,
                    editState = editState.value,
                    deleted = false,
                    invalidated = false,
                    persistedFailure = false,
                    attachments = attachments,
                    controller = conversation,
                    appState = conversation.appState,
                ),
            )
        }
        composeRule.waitUntil(5_000) { availabilityRef.get()?.eligibility?.value is ForwardEligibility.Eligible }
        val original = (availabilityRef.get()?.eligibility?.value as ForwardEligibility.Eligible).payload
        val bubbleReq = pendingRequest("bubble-req-edit", conversation, original)
        persistenceStore.save(bubbleReq)
        surfaces.forwardRequestId = bubbleReq.requestId
        surfaces.forwardSnapshot = original
        surfaces.forwardSheetOpen = true
        composeRule.runOnIdle {
            editState.value = EditState("edited caption", 1, emptyList())
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) {
            val live = availabilityRef.get()?.eligibility?.value as? ForwardEligibility.Eligible
            (live?.payload as? ForwardMessagePayload.Media)?.caption == "edited caption"
        }
        val overlay = requireNotNull(availabilityRef.get()).overlayState(false, surfaces, deleted = false)
        assertFalse(overlay.pickerVisible)
        assertNull(overlay.openPayload)
        retireInvalidBubbleForward(conversation.appState, surfaces) {}
        composeRule.waitUntil(5_000) { persistenceStore.load() == null }
    }

    /** Caption edits immediately block batch submission, retire the batch picker, and discard its persisted entry. */
    @Test
    fun captionEditRetiresBatchPickerAndDiscardsPersistedRequest() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val persistenceStore = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(persistenceStore))
        val original = mediaPayload(conversation)
        val batchStates = ConversationBatchActionStates()
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        composeRule.setContent {
            BatchForwardSheetHost(
                appState = conversation.appState,
                controller = conversation,
                selectedMessages = selected,
                actionStates = batchStates,
                onDismiss = {},
            )
        }
        val batchReq = pendingRequest("batch-req-edit", conversation, original)
        persistenceStore.save(batchReq)
        composeRule.runOnIdle {
            batchStates.forwardRequestId.value = batchReq.requestId
            batchStates.forwardSnapshot.value = listOf(original)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertNotNull(batchStates.forwardSnapshot.value)

        composeRule.runOnIdle {
            conversation.editsByTarget = mapOf(MEDIA_ID to EditState("batch edited caption", 2, emptyList()))
            Snapshot.sendApplyNotifications()
        }
        assertFalse(canSubmitBatchForward(listOf(original), conversation, batchStates))
        composeRule.waitUntil(5_000) { batchStates.forwardSnapshot.value == null && persistenceStore.load() == null }
    }

    /** Off-window native-only selections probe per slot without deadlocking or borrowing a sibling row's verdict. */
    @Test
    fun offWindowNativeSelectionSettlesPerSlotWithoutDeadlockOrCrossRowBleed() {
        val media1Retained = AtomicReference(true)
        val textId = "a1".repeat(32)
        val media2Id = "d6".repeat(32)
        val media2Record =
            timelineRecord(media2Id, 4uL, plaintext = "").copy(
                media = MessageAttachments.acceptedOutcomes(listOf(FORWARD_TEST_LOCATORLESS_PHOTO)),
                sourceEpoch = FORWARD_TEST_LOCATORLESS_PHOTO.sourceEpoch,
            )
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(timelineRecord(textId, 3uL, plaintext = "hi"), media2Record),
            ) { targets ->
                targets.map { target ->
                    val keep = target.messageIdHex != MEDIA_ID || media1Retained.get()
                    val path = "retained-${target.messageIdHex}".takeIf { keep }
                    localAssetFixture(path, if (path != null) 512uL else 0uL)
                }
            }
        val media1Item = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val textItem = conversation.timeline.single { it.record.messageIdHex == textId }
        val media2Item = conversation.timeline.single { it.record.messageIdHex == media2Id }
        val visibleTimeline = mutableStateOf(listOf(media1Item))
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        mountOffWindowBatchObserver(conversation, visibleTimeline, selected, actionStates)
        composeRule.runOnIdle {
            selected[MEDIA_ID] = selectionFor(media1Item, conversation)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { selected[MEDIA_ID]?.action?.forwardPayload != null }
        val media1Payload = requireNotNull(selected[MEDIA_ID]?.action?.forwardPayload)

        composeRule.runOnIdle {
            visibleTimeline.value = listOf(textItem)
            selected[textId] = selectionFor(textItem, conversation)
            conversation.appState.cacheMediaPlaintext("off-window-bump-1", byteArrayOf(1))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) {
            !actionStates.forwardProbeInFlight.value &&
                canSubmitBatchForward(listOf(media1Payload), conversation, actionStates)
        }

        composeRule.runOnIdle {
            media1Retained.set(false)
            visibleTimeline.value = listOf(media2Item)
            selected[media2Id] = selectionFor(media2Item, conversation)
            conversation.appState.cacheMediaPlaintext("off-window-bump-2", byteArrayOf(2))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) {
            !actionStates.forwardProbeInFlight.value &&
                selected[media2Id]?.action?.forwardPayload != null &&
                selected[MEDIA_ID]?.action?.forwardPayload == null
        }
        val media2Payload = requireNotNull(selected[media2Id]?.action?.forwardPayload)
        assertTrue(canSubmitBatchForward(listOf(media2Payload), conversation, actionStates))
        assertFalse(canSubmitBatchForward(listOf(media1Payload, media2Payload), conversation, actionStates))
    }

    /** Restored media picker gates confirmation during suspended probe and discards when native bytes are missing. */
    @Test
    fun restoredMediaPickerGatesSuspendedProbeAndDiscardsWhenUnavailable() {
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val started = AtomicReference<CompletableDeferred<Unit>?>(null)
        val retained = AtomicReference(true)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                started.get()?.complete(Unit)
                gate.get()?.let { withTimeout(5_000) { it.await() } }
                targets.map {
                    val path = "restored-${it.attachmentIndex}".takeIf { retained.get() }
                    localAssetFixture(path, if (path != null) 512uL else 0uL)
                }
            }
        val persistenceStore = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(persistenceStore))
        conversation.appState.accountListLoaded = true
        persistenceStore.save(pendingRequest("restored-media-1", conversation, mediaPayload(conversation)))

        val pause = CompletableDeferred<Unit>()
        val probeStarted = CompletableDeferred<Unit>()
        gate.set(pause)
        started.set(probeStarted)
        composeRule.setContent {
            RestoredForwardRequestHost(appState = conversation.appState, controller = conversation)
        }
        composeRule.waitUntil(5_000) { probeStarted.isCompleted }
        assertNotNull(persistenceStore.load())

        retained.set(false)
        gate.set(null)
        started.set(null)
        pause.complete(Unit)
        composeRule.waitUntil(5_000) { persistenceStore.load() == null }
    }

    /** Native-only missing-to-retained transitions refresh viewer eligibility on reopen and on live revision bump. */
    @Test
    fun nativeOnlyMissingToRetainedTransitionUpdatesViewerWithoutMutatingHostCaches() {
        val retained = AtomicReference(false)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map {
                    val path = "native-ready-${it.attachmentIndex}".takeIf { retained.get() }
                    localAssetFixture(path, if (path != null) 512uL else 0uL)
                }
            }
        val mounted = composeRule.mountForwardFixture(conversation)
        val blocked = ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment)
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value == blocked }

        composeRule.runOnIdle {
            retained.set(true)
            mounted.viewerOpen.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            mounted.viewerOpen.value = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value is ForwardEligibility.Eligible }

        composeRule.runOnIdle {
            retained.set(false)
            conversation.appState.bumpMediaCacheRevision()
        }
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value == blocked }
        composeRule.runOnIdle {
            retained.set(true)
            conversation.appState.bumpMediaCacheRevision()
        }
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value is ForwardEligibility.Eligible }
    }

    private fun mountBatchHandoffHost(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ) {
        val deleteStates = ConversationBatchDeleteStates()
        val copier = ClipboardCopier(conversation.appState.appContext, {}, {})
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val selectable = projectSelectableMessages(conversation.timeline, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable))
            val uiState =
                rememberConversationBatchSelectionUiState(
                    selectedMessages = selected,
                    chatId = conversation.group.groupIdHex,
                    activeAccountRef = conversation.appState.activeAccountRef,
                    runtimeGeneration = conversation.appState.runtimeGeneration,
                    composerGate = ComposerGate.COMPOSER,
                    restrictLocalActions = false,
                    appState = conversation.appState,
                )
            val batch =
                ConversationBatchSelection(
                    selectionMode = true,
                    uiState = uiState,
                    selectedMessages = selected,
                    actionStates = actionStates,
                    deleteStates = deleteStates,
                    clipboard = copier,
                    documentSaveFallback = DocumentSaveFallback { _, _, _, _ -> },
                )
            BatchForwardSnapshotEffect(batch)
            LaunchedEffect(conversation) {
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
        }
    }

    private fun mountOffWindowBatchObserver(
        conversation: ConversationController,
        visibleTimeline: MutableState<List<TimelineMessage>>,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ) {
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val currentTimeline = visibleTimeline.value
            val selectable = projectSelectableMessages(currentTimeline, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(currentTimeline, lazyOf(selectable))
            LaunchedEffect(conversation, currentTimeline) {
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
        }
    }

    private fun selectionFor(
        item: TimelineMessage,
        conversation: ConversationController,
    ): BatchMessageSelection {
        val projected = projectSelectableMessages(listOf(item), conversation, 10uL)
        return requireNotNull(projected[item.record.messageIdHex])
    }

    private fun mediaPayload(conversation: ConversationController): ForwardMessagePayload.Media =
        ForwardMessagePayload.Media(
            sourceGroupIdHex = conversation.group.groupIdHex,
            sourceMessageIdHex = MEDIA_ID,
            caption = null,
            attachments = listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
        )

    private fun pendingRequest(
        id: String,
        conversation: ConversationController,
        payload: ForwardMessagePayload,
    ): PendingForwardRequest =
        PendingForwardRequest(
            requestId = id,
            sourceAccountRef = requireNotNull(conversation.boundAccountRef),
            originGroupIdHex = conversation.group.groupIdHex,
            payloads = listOf(payload),
            destinationAccountRef = null,
            selectedGroupIds = emptyList(),
        )

    private class InMemoryPendingForwardStore : PendingForwardRequestStore {
        private var current: PendingForwardRequest? = null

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

    private companion object {
        val MEDIA_ID = FORWARD_TEST_MEDIA_ID
    }
}
