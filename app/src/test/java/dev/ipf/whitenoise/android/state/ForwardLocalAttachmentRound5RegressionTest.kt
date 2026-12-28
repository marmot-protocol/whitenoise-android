package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSheetHost
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.canSubmitBatchForward
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.messages.RestoredForwardRequestHost
import dev.ipf.whitenoise.android.ui.conversation.messages.overlayState
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Round 5 boundary regressions: populated displayName persistence round-trip and legacy compatibility,
 * delayed authoritative timeline and initial photo-seed restoration, pre-recomposition bubble confirmation,
 * off-window reacquisition, transient restore failure & stale revision rejection, native-only viewer eviction,
 * and behavioral batch dismissal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound5RegressionTest {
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

    /** Codec preserves displayName across round-trip and still accepts legacy JSON written without displayName. */
    @Test
    fun pendingForwardCodecPreservesDisplayNameAndAcceptsLegacyPersistedMedia() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val ref1 = FORWARD_TEST_LOCATORLESS_PHOTO.copy(displayName = "Holiday Photo 1.png")
        val ref2 =
            FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                ciphertextSha256 = "f1".repeat(32),
                plaintextSha256 = "f2".repeat(32),
                fileName = "photo2.png",
                displayName = "Holiday Photo 2.png",
            )
        val albumPayload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = MEDIA_ID,
                caption = "Trip",
                attachments = listOf(ForwardAttachmentSource(0, ref1), ForwardAttachmentSource(1, ref2)),
            )
        val request =
            PendingForwardRequest(
                requestId = "album-roundtrip",
                sourceAccountRef = requireNotNull(conversation.boundAccountRef),
                originGroupIdHex = conversation.group.groupIdHex,
                payloads = listOf(albumPayload),
                destinationAccountRef = null,
                selectedGroupIds = emptyList(),
            )
        val encoded = encodePendingForwardRequest(request)
        val decoded = requireNotNull(decodePendingForwardRequest(encoded))
        val decodedMedia = decoded.payloads.single() as ForwardMessagePayload.Media
        assertEquals("Holiday Photo 1.png", decodedMedia.attachments[0].reference?.displayName)
        assertEquals("Holiday Photo 2.png", decodedMedia.attachments[1].reference?.displayName)
        assertEquals(albumPayload, decodedMedia)

        // Legacy persisted JSON without displayName must still decode and match live MDK rows with displayName.
        val legacyJson = JSONObject(encoded.decodeToString())
        val attachmentsJson = legacyJson.getJSONArray("payloads").getJSONObject(0).getJSONArray("attachments")
        for (i in 0 until attachmentsJson.length()) {
            attachmentsJson.getJSONObject(i).getJSONObject("reference").remove("displayName")
        }
        val legacyDecoded = requireNotNull(decodePendingForwardRequest(legacyJson.toString().encodeToByteArray()))
        val legacyMedia = legacyDecoded.payloads.single() as ForwardMessagePayload.Media
        assertEquals("", legacyMedia.attachments[0].reference?.displayName)
        assertTrue(matchesForwardMediaPayload(albumPayload, legacyMedia))
    }

    /** Delayed authoritative timeline (empty or photo seed) keeps restored media pending without discarding. */
    @Test
    fun restoredMediaStaysPendingAcrossEmptyTimelineAndPhotoSeedUntilAuthoritative() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val liveItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val payload = mediaPayloadFor(conversation)
        val store = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(store))
        conversation.appState.accountListLoaded = true
        store.save(pendingRequestFor("delayed-restore", conversation, payload))
        // Simulate empty startup timeline before first authoritative page arrives.
        conversation.hasPublishedAuthoritativeTimeline = false
        conversation.timeline = emptyList()
        assertEquals(
            ForwardMediaSourceState.Pending,
            conversation.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false),
        )
        composeRule.setContent {
            RestoredForwardRequestHost(appState = conversation.appState, controller = conversation)
        }
        composeRule.waitForIdle()
        assertNotNull("empty timeline must not discard restored request", store.load())
        assertRestoredForwardConfirmDisabled()

        // Simulate display-only initial photo seed with empty tags before authoritative page replaces it.
        composeRule.runOnIdle {
            val seedRecord = liveItem.record.copy(tags = emptyList())
            conversation.initialTimelineSeedActive = true
            conversation.timeline = listOf(liveItem.copy(record = seedRecord, projected = null, isInitialSeed = true))
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertEquals(
            ForwardMediaSourceState.Pending,
            conversation.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false),
        )
        assertNotNull("initial photo seed must not discard restored request", store.load())

        // Authoritative page arrives -> transitions to Valid.
        composeRule.runOnIdle {
            conversation.initialTimelineSeedActive = false
            conversation.hasPublishedAuthoritativeTimeline = true
            conversation.timeline = listOf(liveItem)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        assertEquals(
            ForwardMediaSourceState.Valid,
            conversation.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false),
        )
    }

    /** Already-captured bubble canConfirm callback rejects live caption edit and delete without recomposition. */
    @Test
    fun capturedBubbleConfirmCallbackRejectsLiveEditAndDeleteBeforeRecomposition() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained-${it.attachmentIndex}", 512uL) }
            }
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val attachments = MessageAttachmentSet(conversation.attachmentsFor(mediaItem), emptyList())
        val availabilityRef = AtomicReference<MessageBubbleForwardAvailability?>(null)
        val surfaces = MessageBubbleSurfaceState(MessageReportRegistry(), "bubble-key")
        composeRule.setContent {
            availabilityRef.set(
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
        }
        composeRule.waitUntil(5_000) { availabilityRef.get()?.eligibility?.value is ForwardEligibility.Eligible }
        val eligible = (availabilityRef.get()?.eligibility?.value as ForwardEligibility.Eligible).payload
        surfaces.forwardSnapshot = eligible
        surfaces.forwardSheetOpen = true
        val capturedOverlay = requireNotNull(availabilityRef.get()).overlayState(false, surfaces, deleted = false)
        assertTrue(capturedOverlay.canConfirm())

        // Mutate controller editsByTarget WITHOUT letting Compose recompose -> captured callback must fail closed.
        conversation.editsByTarget = mapOf(MEDIA_ID to EditState("edited before recompose", 1, emptyList()))
        assertFalse(
            "captured bubble confirm callback must reject live edit before recomposition",
            capturedOverlay.canConfirm(),
        )
        conversation.editsByTarget = emptyMap()
        assertTrue(capturedOverlay.canConfirm())

        // Mutate deletedMessageIds WITHOUT recomposition -> captured callback must fail closed.
        conversation.deletedMessageIds = setOf(MEDIA_ID)
        assertFalse(
            "captured bubble confirm callback must reject live deletion before recomposition",
            capturedOverlay.canConfirm(),
        )
    }

    /** Off-window media selection recovers when native bytes are reacquired while remaining off-window. */
    @Test
    fun offWindowSelectionRecoversAfterMissWhenAttachmentIsReacquiredOffWindow() {
        val retained = AtomicReference(true)
        val textId = "a2".repeat(32)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(timelineRecord(textId, 3uL, plaintext = "visible")),
            ) { targets ->
                targets.map {
                    val path = "retained-${it.attachmentIndex}".takeIf { retained.get() }
                    localAssetFixture(path, if (path != null) 512uL else 0uL)
                }
            }
        val mediaItem = conversation.timeline.single { it.record.messageIdHex == MEDIA_ID }
        val textItem = conversation.timeline.single { it.record.messageIdHex == textId }
        val visibleTimeline = mutableStateOf(listOf(mediaItem))
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        mountBatchObserver(conversation, visibleTimeline, selected, actionStates)
        composeRule.runOnIdle {
            val projected = projectSelectableMessages(listOf(mediaItem), conversation, 10uL)
            selected[MEDIA_ID] = requireNotNull(projected[MEDIA_ID])
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { selected[MEDIA_ID]?.action?.forwardPayload != null }
        val mediaPayload = requireNotNull(selected[MEDIA_ID]?.action?.forwardPayload)

        // Scroll off-window and lose native availability -> payload clears.
        composeRule.runOnIdle {
            retained.set(false)
            visibleTimeline.value = listOf(textItem)
            conversation.appState.bumpMediaCacheRevision()
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) {
            !actionStates.forwardProbeInFlight.value && selected[MEDIA_ID]?.action?.forwardPayload == null
        }

        // Reacquire native bytes while STILL off-window -> must recover payload and allow confirmation.
        composeRule.runOnIdle {
            retained.set(true)
            conversation.appState.bumpMediaCacheRevision()
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) {
            !actionStates.forwardProbeInFlight.value &&
                selected[MEDIA_ID]?.action?.forwardPayload == mediaPayload &&
                canSubmitBatchForward(listOf(mediaPayload), conversation, actionStates)
        }
    }

    /** Transient restore error preserves request; stale revision completions cannot authorize newer revisions. */
    @Test
    fun restoredTransientErrorPreservesRequestAndStaleRevisionCompletionIsRejected() {
        val callCount = AtomicInteger(0)
        val firstGate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val firstStarted = AtomicReference<CompletableDeferred<Unit>?>(null)
        val mode = AtomicReference("fail")
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                callCount.incrementAndGet()
                val pause = firstGate.getAndSet(null)
                if (pause != null) {
                    firstStarted.get()?.complete(Unit)
                    withTimeout(5_000) { pause.await() }
                    return@createForwardLocalProbeController targets.map { localAssetFixture("stale-hit", 512uL) }
                }
                when (mode.get()) {
                    "fail" -> error("transient native error")
                    "miss" -> targets.map { localAssetFixture(null, 0uL) }
                    else -> targets.map { localAssetFixture("ok", 512uL) }
                }
            }
        val store = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(store))
        conversation.appState.accountListLoaded = true
        store.save(pendingRequestFor("transient-restore", conversation, mediaPayloadFor(conversation)))
        composeRule.setContent {
            RestoredForwardRequestHost(appState = conversation.appState, controller = conversation)
        }
        composeRule.waitUntil(5_000) { callCount.get() >= 1 + FORWARD_INDETERMINATE_RETRY_LIMIT }
        composeRule.waitForIdle()
        assertNotNull("transient native error must preserve restored request", store.load())
        assertRestoredForwardConfirmDisabled()

        // Start a fresh probe that returns a hit, then bump revision where native is missing -> must discard.
        val pause = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        firstStarted.set(started)
        firstGate.set(pause)
        composeRule.runOnIdle { conversation.appState.bumpMediaCacheRevision() }
        composeRule.waitUntil(5_000) { started.isCompleted }
        composeRule.runOnIdle {
            mode.set("miss")
            conversation.appState.bumpMediaCacheRevision()
        }
        pause.complete(Unit)
        composeRule.waitUntil(5_000) { store.load() == null }
    }

    /** Waits for the restored picker to publish the confirmation button in merged semantics. */
    private fun assertRestoredForwardConfirmDisabled() {
        val confirmTag = "forward.confirm"
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasTestTag(confirmTag))
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .size == 1
        }
        composeRule.onNodeWithTag(confirmTag).assertIsDisplayed().assertIsNotEnabled()
    }

    /** Native-only eviction (hourly Keep cleanup) clears viewer Forward on reopen without mutating host caches. */
    @Test
    fun viewerNativeOnlyEvictionClearsForwardOnReopenWithoutHostCacheBump() {
        val retained = AtomicReference(true)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map {
                    val path = "retained-${it.attachmentIndex}".takeIf { retained.get() }
                    localAssetFixture(path, if (path != null) 512uL else 0uL)
                }
            }
        val mounted = composeRule.mountForwardFixture(conversation)
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value is ForwardEligibility.Eligible }

        // Close viewer, evict natively WITHOUT bumping Android's mediaCacheRevision, then reopen viewer.
        composeRule.runOnIdle {
            mounted.viewerOpen.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            retained.set(false)
            mounted.viewerOpen.value = true
            Snapshot.sendApplyNotifications()
        }
        val blocked = ForwardEligibility.Blocked(ForwardBlockedReason.UnavailableAttachment)
        composeRule.waitUntil(5_000) { mounted.viewerEligibility.value == blocked }
        assertFalse(mounted.viewerActions?.forward?.invoke(mounted.viewerPage) == true)
    }

    /** Behavioral batch dismissal clears snapshot, selection and persisted request while keeping all captured items. */
    @Test
    fun batchForwardSheetHostPreservesPayloadsAndClearsSelectionOnDismiss() {
        val conversation = createForwardLocalProbeController(controllers) { emptyList() }
        val store = InMemoryPendingForwardStore()
        conversation.appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(store))
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val p1 = ForwardMessagePayload.Text(conversation.group.groupIdHex, "m1", "first")
        val p2 = ForwardMessagePayload.Text(conversation.group.groupIdHex, "m2", "second")
        val initial = requireNotNull(projectSelectableMessages(conversation.timeline, conversation, 10uL)[MEDIA_ID])
        selected[MEDIA_ID] = initial
        actionStates.forwardSnapshot.value = listOf(p1, p2)

        composeRule.setContent {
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
        composeRule.waitForIdle()
        val reqId = requireNotNull(actionStates.forwardRequestId.value)
        store.save(
            PendingForwardRequest(
                requestId = reqId,
                sourceAccountRef = requireNotNull(conversation.boundAccountRef),
                originGroupIdHex = conversation.group.groupIdHex,
                payloads = listOf(p1, p2),
                destinationAccountRef = null,
                selectedGroupIds = emptyList(),
            ),
        )
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.waitUntil(5_000) {
            actionStates.forwardSnapshot.value == null && selected.isEmpty() && store.load() == null
        }
    }

    private fun mountBatchObserver(
        conversation: ConversationController,
        visibleTimeline: androidx.compose.runtime.MutableState<List<TimelineMessage>>,
        selected: androidx.compose.runtime.snapshots.SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ) {
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val current = visibleTimeline.value
            val selectable = projectSelectableMessages(current, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(current, lazyOf(selectable))
            LaunchedEffect(conversation, current) {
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

    private fun mediaPayloadFor(conversation: ConversationController): ForwardMessagePayload.Media =
        ForwardMessagePayload.Media(
            sourceGroupIdHex = conversation.group.groupIdHex,
            sourceMessageIdHex = MEDIA_ID,
            caption = null,
            attachments = listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
        )

    private fun pendingRequestFor(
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
