package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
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
 * Round 7 regressions covering real picker confirmation failure/retry and recomposition stability,
 * off-window caption edit rejection on confirm, exhausted periodic batch refresh resilience, and
 * single native history scan for mounted off-window restored albums.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardLocalAttachmentRound7RegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    /** Releases any started controllers after each test. */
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

    /** Real picker confirm keeps the dialog mounted across transient failure and parent recomposition, then retries. */
    @Test
    fun confirmStaysMountedOnTransientFailureAndSurvivesParentRecompositionUntilRetrySucceeds() {
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                targets.map { localAssetFixture("retained", 128uL) }
            }
        val store = installStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val payload = ForwardMessagePayload.Text(conversation.group.groupIdHex, "m1", "hello")
        val request = pendingRequest("confirm-retry-1", conversation, listOf(payload))
        store.save(request)
        val allowSubmit = AtomicBoolean(false)
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val verifyCalls = AtomicInteger(0)
        val dismissed = AtomicBoolean(false)
        val recomposeTick = mutableIntStateOf(0)

        composeRule.setContent {
            // Observe an unrelated parent counter so we can force parent recomposition mid-verification.
            val tick = recomposeTick.intValue
            ForwardMessageSheet(
                appState = conversation.appState,
                payloads = listOf(payload),
                sourceAccountRef = conversation.boundAccountRef,
                originGroupIdHex = conversation.group.groupIdHex,
                restoredRequest = request,
                confirmEnabled = tick >= 0,
                canSubmit = { tick >= 0 },
                verifySubmit = {
                    verifyCalls.incrementAndGet()
                    gate.getAndSet(null)?.await()
                    allowSubmit.get()
                },
                onDismiss = { dismissed.set(true) },
            )
        }
        awaitConfirmEnabled()

        // First tap fails verification -> dialog must stay visibly mounted with confirm re-enabled for retry.
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { verifyCalls.get() == 1 && isConfirmEnabled() }
        assertFalse("failed verification must not dismiss the picker", dismissed.get())
        assertEquals(request.requestId, store.current?.requestId)
        composeRule.onNodeWithTag("forward.confirm").assertIsDisplayed().assertIsEnabled()

        // Second tap suspends while parent recomposes -> coordinator must stay alive and complete on release.
        val pause = CompletableDeferred<Unit>()
        gate.set(pause)
        allowSubmit.set(true)
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { verifyCalls.get() == 2 }
        composeRule.runOnIdle {
            recomposeTick.intValue += 1
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        pause.complete(Unit)
        composeRule.waitUntil(timeoutMillis = 5_000) { dismissed.get() && store.current == null }
        assertNotNull(conversation.appState.forwarding.state.value)
    }

    /** Off-window caption edit after restoration is rejected on real confirm tap even for locator-backed media. */
    @Test
    fun restoredOffWindowCaptionEditRejectsConfirmAndDiscardsRequest() {
        val offWindowId = "c1".repeat(32)
        val locatorRef = locatorBackedPhoto("https://blossom.example/c1")
        val recordRef = AtomicReference(recordWithMedia(offWindowId, 1uL, locatorRef, plaintext = "original"))
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                onOpenMessageWindow = { id -> recordRef.get().takeIf { it.messageIdHex == id } },
            ) { targets -> targets.map { localAssetFixture("retained", 128uL) } }
        val store = installStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val payload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = offWindowId,
                caption = "original",
                attachments = listOf(ForwardAttachmentSource(0, locatorRef)),
            )
        val request = pendingRequest("off-window-edit-restore", conversation, listOf(payload))
        store.save(request)

        composeRule.setContent { RestoredForwardRequestHost(conversation.appState, conversation) }
        awaitConfirmEnabled()

        // Mutate the off-window MDK record with a caption edit BEFORE tapping Confirm.
        recordRef.set(
            recordWithMedia(offWindowId, 1uL, locatorRef, plaintext = "edited after restore").copy(
                edit = TimelineEditSummaryFfi(1uL, "edit-c1", 20uL),
            ),
        )
        composeRule.onNodeWithTag("forward.confirm").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current == null }
        assertNull("edited off-window source must never start forwarding", conversation.appState.forwarding.state.value)
    }

    /** Exhausted periodic batch refresh retries preserve snapshot and persistence while blocking submission. */
    @Test
    fun exhaustedPeriodicBatchRefreshPreservesOpenSnapshotWhileBlockingConfirm() {
        val shouldFail = AtomicBoolean(false)
        val probeCalls = AtomicInteger(0)
        val conversation =
            createForwardLocalProbeController(controllers) { targets ->
                probeCalls.incrementAndGet()
                if (shouldFail.get()) throw IOException("transient native busy")
                targets.map { localAssetFixture("retained", 512uL) }
            }
        val store = installStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val selected = mutableStateMapOf<String, BatchMessageSelection>()
        val actionStates = ConversationBatchActionStates()
        val mediaPayload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = FORWARD_TEST_MEDIA_ID,
                caption = null,
                attachments = listOf(ForwardAttachmentSource(0, FORWARD_TEST_LOCATORLESS_PHOTO)),
            )
        mountBatchForwardObserver(conversation, selected, actionStates, freshnessIntervalMs = 80L)
        composeRule.runOnIdle {
            selected[FORWARD_TEST_MEDIA_ID] =
                projectSelectableMessages(conversation.timeline, conversation, 10uL).getValue(FORWARD_TEST_MEDIA_ID)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            selected[FORWARD_TEST_MEDIA_ID]?.action?.forwardPayload == mediaPayload &&
                canSubmitBatchForward(listOf(mediaPayload), conversation, actionStates)
        }
        composeRule.runOnIdle {
            actionStates.forwardSnapshot.value = listOf(mediaPayload)
            Snapshot.sendApplyNotifications()
        }
        composeRule.onNodeWithTag("forward.confirm").assertExists()
        composeRule.waitUntil(timeoutMillis = 5_000) { store.current?.payloads == listOf(mediaPayload) }
        val initialRevision = conversation.appState.mediaCacheRevision.value

        val callsBeforeFail = probeCalls.get()
        shouldFail.set(true)
        composeRule.waitUntil(timeoutMillis = 5_000) {
            probeCalls.get() >= callsBeforeFail + 1 + FORWARD_INDETERMINATE_RETRY_LIMIT &&
                !canSubmitBatchForward(listOf(mediaPayload), conversation, actionStates)
        }
        assertEquals(initialRevision, conversation.appState.mediaCacheRevision.value)
        assertEquals(mediaPayload, selected[FORWARD_TEST_MEDIA_ID]?.action?.forwardPayload)
        assertEquals(listOf(mediaPayload), actionStates.forwardSnapshot.value)
        assertNotNull("persisted batch request must not be discarded on transient refresh failure", store.current)
    }

    /** Mounted off-window restored album waits for source validation so attachment history is scanned only once. */
    @Test
    fun mountedRestoredOffWindowAlbumScansAttachmentHistoryOnlyOnce() {
        val offWindowId = "d8".repeat(32)
        val offWindowSource = "e9".repeat(32)
        val historyScans = AtomicInteger(0)
        val refs =
            listOf(
                FORWARD_TEST_LOCATORLESS_PHOTO,
                FORWARD_TEST_LOCATORLESS_PHOTO.copy(
                    ciphertextSha256 = "f4".repeat(32),
                    plaintextSha256 = "f5".repeat(32),
                    fileName = "album-1.png",
                ),
            )
        val offWindowRecord =
            timelineRecord(offWindowId, 1uL, plaintext = "").copy(
                tags = refs.map { MessageTagFfi(listOf("imeta")) },
                media = MessageAttachments.acceptedOutcomes(refs),
                sourceEpoch = refs.first().sourceEpoch,
                sourceMessageIdHex = offWindowSource,
            )
        val historyEntries = offWindowAlbumHistoryEntries(offWindowId, offWindowSource, refs)
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                onOpenMessageWindow = { id -> offWindowRecord.takeIf { it.messageIdHex == id } },
                onAttachmentHistoryPage = {
                    historyScans.incrementAndGet()
                    AttachmentPageReadFfi.Page(
                        AttachmentPageFfi(historyEntries, allocateForwardTestAttachmentVersion(), null, false),
                    )
                },
            ) { targets -> targets.map { localAssetFixture("album-${it.attachmentIndex}", 256uL) } }
        val store = installStore(conversation)
        attachDestinationChat(conversation)
        conversation.appState.accountListLoaded = true
        val payload =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = conversation.group.groupIdHex,
                sourceMessageIdHex = offWindowId,
                caption = null,
                attachments = refs.mapIndexed { idx, ref -> ForwardAttachmentSource(idx, ref) },
            )
        store.save(pendingRequest("off-window-album-restore", conversation, listOf(payload)))

        composeRule.setContent {
            CompositionLocalProvider(LocalForwardNativeFreshnessIntervalMs provides 0L) {
                RestoredForwardRequestHost(conversation.appState, conversation)
            }
        }
        awaitConfirmEnabled()
        assertEquals("off-window restored album must scan attachment history exactly once", 1, historyScans.get())
    }

    /** Mounts the real batch selection observer and [BatchForwardSheetHost] for periodic refresh tests. */
    private fun mountBatchForwardObserver(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
        freshnessIntervalMs: Long,
    ) {
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            val selectable = projectSelectableMessages(conversation.timeline, conversation, 10uL)
            val index = ConversationTimelineSelectionIndex(conversation.timeline, lazyOf(selectable))
            LaunchedEffect(conversation) {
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

    /** Builds attachment history entries matching an off-window multi-attachment album record. */
    private fun offWindowAlbumHistoryEntries(
        messageIdHex: String,
        sourceMessageIdHex: String,
        refs: List<MediaAttachmentReferenceFfi>,
    ): List<AttachmentEntryFfi> =
        refs.mapIndexed { idx, ref ->
            AttachmentEntryFfi(
                messageIdHex = messageIdHex,
                sourceMessageIdHex = sourceMessageIdHex,
                sender = "sender",
                timelineAt = 1uL,
                receivedAt = 1uL,
                sourceEpoch = 1uL,
                role = AttachmentRoleFfi.SHARED,
                category = AttachmentCategoryFfi.IMAGE,
                attachment = MediaAttachmentOutcomeFfi.Accepted(idx.toUInt(), ref),
            )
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

    /** Installs a main-immediate in-memory store for deterministic pending-forward assertions. */
    private fun installStore(conversation: ConversationController): Round7ForwardStore {
        val store = Round7ForwardStore()
        conversation.appState.forwardRequestPersistence.override(
            SerializedPendingForwardRequestStore(store, ioDispatcher = Dispatchers.Main.immediate),
        )
        return store
    }

    /** Minimal in-memory [PendingForwardRequestStore] for Round 7 regression assertions. */
    private class Round7ForwardStore : PendingForwardRequestStore {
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

    /** Builds a pending forward request pre-targeted at `dest-group`. */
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
}
