package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.POLL_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_MEDIA_TYPE
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.assertDraftlessMediaUsesTokenBoundNativeAdmission
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.attachedChatsController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fixtureScopes
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReplyRevisionStub
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.pendingVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollCoordinator
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollMode
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollWriter
import dev.ipf.whitenoise.android.ui.conversation.revealSentAtLiveTail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationMediaSendReconciliationIntegrationTest {
    /** A cancelled fixture waits for controller and mutation cleanup before releasing Main. */
    @Test
    fun cancelledFixtureOwnerWaitsForControllerAndMutationCleanup() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            var mutationFinished = false
            var ownerObservedCompletion = false
            val cleanupStarted = CompletableDeferred<Unit>()
            val releaseCleanup = CompletableDeferred<Unit>()
            fixtureScopes(controller).first().launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) {
                        cleanupStarted.complete(Unit)
                        releaseCleanup.await()
                    }
                }
            }
            state.mutationsScope.launch {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        yield()
                        mutationFinished = true
                    }
                }
            }
            val owner =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        finishMediaFixture(controller, state)
                        ownerObservedCompletion = mutationFinished
                    }
                }
            try {
                owner.cancel()
                cleanupStarted.await()
                runCurrent()
                assertFalse("fixture owner must wait for controller IO cleanup", owner.isCompleted)
                releaseCleanup.complete(Unit)
                owner.join()
                assertTrue(ownerObservedCompletion)
                assertTrue(state.mutationsScope.coroutineContext.job.isCompleted)
            } finally {
                releaseCleanup.complete(Unit)
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Group-details viewers can retry terminal native work without a platform-open destination. */
    @Test
    fun mediaLibraryRetryWithNoOpenDestinationAdmitsNativeWork() = assertLibraryRetry(accepted = true)

    /** Refused native admission reaches the library failure callback exactly once, without a platform open. */
    @Test
    fun mediaLibraryRetryFailureWithNoOpenDestinationReportsOnce() = assertLibraryRetry(accepted = false)

    /** Exercises the shipping controller through the generated native boundary with no conversation route. */
    @Suppress("LongMethod") // One ordered native admission retains both null-destination outcomes and cleanup.
    private fun assertLibraryRetry(accepted: Boolean) =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            var nativeState = AttachmentTransferStateFfi.FAILED
            var admissions = 0
            val engine =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, args ->
                    when (val name = method.name.substringBefore('-')) {
                        "toString" -> "library-retry-boundary"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                        "attachmentLocalAssets" -> listOf(localAssetFixture(null, 0u))
                        "attachmentTransferSnapshot" ->
                            AttachmentTransferSnapshotFfi(
                                listOf(
                                    AttachmentTransferStatusFfi("native-job", nativeState, null, 1u, 0u, null, null),
                                ),
                            )
                        "downloadAttachmentAgain" -> {
                            admissions++
                            if (accepted) {
                                nativeState = AttachmentTransferStateFfi.QUEUED
                                "new-job"
                            } else {
                                null
                            }
                        }
                        else -> error("Unexpected library retry call: $name")
                    }
                } as MarmotInterface
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("test", engine))
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    markdownParser = { emptyMarkdownDocument() },
                )
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                assertNull(controller.attachmentOpenRequest(CONFIRMED_MESSAGE_ID, 0))
                var acceptedCallbacks = 0
                var failedCallbacks = 0
                var failure: Throwable? = null
                val result = CompletableDeferred<Unit>()
                assertTrue(
                    controller.retryAttachmentTransfer(
                        CONFIRMED_MESSAGE_ID,
                        0,
                        onAccepted = {
                            acceptedCallbacks++
                            result.complete(Unit)
                        },
                        onFailure = {
                            failedCallbacks++
                            failure = it
                            result.complete(Unit)
                        },
                    ),
                )
                result.await()
                assertEquals(1, admissions)
                assertEquals(if (accepted) 1 else 0, acceptedCallbacks)
                assertEquals(if (accepted) 0 else 1, failedCallbacks)
                // The surface needs the cause to tell a storage park from any other failure.
                assertEquals(!accepted, failure != null)
                if (accepted) {
                    assertNull(state.toast)
                } else {
                    assertEquals(
                        AppText.Resource(dev.ipf.whitenoise.android.R.string.media_couldnt_load),
                        state.toast?.title,
                    )
                }
                val openRequest = controller.attachmentOpenRequest(CONFIRMED_MESSAGE_ID, 0)
                assertFalse(openRequest?.let(state.attachmentOpens::hasIntent) == true)
                assertFalse(controller.hasAttachmentDownloadIntent(CONFIRMED_MESSAGE_ID, 0))
                controller.onCleared()
                val accepted =
                    controller.retryAttachmentTransfer(CONFIRMED_MESSAGE_ID, 0, onAccepted = {}, onFailure = {})
                assertFalse(accepted)
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Batched and overlapping separate file sends retain their visible order through each canonical echo. */
    @Test
    fun pendingFileSiblingsKeepConfirmedSendPositions() = assertPendingFileOrder(failSecond = false)

    /** A failed sibling releases the transient bridge instead of pinning completed rows forever. */
    @Test
    fun failedFileSiblingReleasesConfirmedSendPosition() = assertPendingFileOrder(failSecond = true)

    /** Drives real queue, publish and projection handoffs, including both scheduling patterns. */
    @Suppress("LongMethod") // The intermediate and settled frames are essential to the ordering regression.
    private fun assertPendingFileOrder(failSecond: Boolean) =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            try {
                for (queueTogether in listOf(true, false)) {
                    val state = mediaSendReconciliationAppState()
                    val reference = mediaReference().copy(mediaType = "application/zip", fileName = "file.zip")
                    var publishes = 0
                    var second: ConversationController.QueuedAttachmentSend? = null
                    val secondId = "e5".repeat(32)
                    val controller =
                        ConversationController(
                            appState = state,
                            initialGroup = group(),
                            initialMemberSnapshot = memberSnapshot(),
                            groupRosterReader = { _, _ -> authoritativeRoster() },
                            clockMillis = { 100_000L },
                            mediaUploader = { _, _, _ ->
                                if (failSecond && publishes == 1) error("second file upload failed")
                                uploadResult(reference).copy(sent = null)
                            },
                            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                            mediaPublisher = { _, _, _, _ ->
                                val id = if (publishes++ == 0) CONFIRMED_MESSAGE_ID else secondId
                                acceptedPendingSummary().copy(messageIds = listOf(id))
                            },
                        )

                    suspend fun queueFile(): ConversationController.QueuedAttachmentSend {
                        val attachment =
                            PendingAttachment(byteArrayOf(1, 2, 3, 4), reference.mediaType, reference.fileName)
                        return checkNotNull(controller.queueAttachments(listOf(attachment), null))
                    }
                    try {
                        controller.retryMembers()
                        val first = queueFile()
                        if (queueTogether) second = queueFile()
                        controller.uploadQueued(first)
                        // Separate sends can queue after upload returns but before its relay echo arrives.
                        if (!queueTogether) second = queueFile()
                        val pendingId =
                            controller.timeline
                                .last()
                                .record.messageIdHex
                        applyProjection(controller, projectedMediaMessage(200u, reference))
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                        assertEquals(
                            listOf(CONFIRMED_MESSAGE_ID, pendingId),
                            controller.timeline.map { it.record.messageIdHex },
                        )
                        assertTrue(controller.timeline.first().timelineOrder < controller.timeline.last().timelineOrder)
                        controller.uploadQueued(checkNotNull(second))
                        if (!failSecond) {
                            val projection = projectedMediaMessage(201u, reference).copy(messageIdHex = secondId)
                            applyProjection(controller, projection)
                        }
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                        val overrides =
                            ConversationController::class.java
                                .getDeclaredField("localTimelineTimestampOverrides")
                                .apply { isAccessible = true }
                                .get(controller) as Map<*, *>
                        assertFalse(
                            "completed sends must return to MDK positions after sibling settlement",
                            overrides.containsKey(CONFIRMED_MESSAGE_ID),
                        )
                    } finally {
                        finishMediaFixture(controller, state)
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Both a file and a multi-image album reveal after durable acceptance, including a canonical echo. */
    @Test
    fun acceptedFileAndAlbumFromHistorySnapAfterCanonicalReplacement() =
        runTest {
            for (count in listOf(1, 2)) {
                val reference =
                    if (count == 1) {
                        mediaReference().copy(mediaType = "application/pdf", fileName = "file.pdf")
                    } else {
                        mediaReference()
                    }
                val controller =
                    ConversationController(
                        appState = mediaSendReconciliationAppState(),
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                        mediaUploader = { _, _, _ ->
                            uploadResult(reference).copy(
                                attachments = List(count) { MediaUploadAttachmentResultFfi(reference, 4uL) },
                                sent = null,
                            )
                        },
                        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                        mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
                    )
                controller.retryMembers()
                try {
                    assertMediaHistoryReveal(controller, count, reference)
                } finally {
                    controller.onCleared()
                }
            }
        }

    /** Uses the production queue/upload callback and replaces its row during the first layout frame. */
    private suspend fun kotlinx.coroutines.CoroutineScope.assertMediaHistoryReveal(
        controller: ConversationController,
        count: Int,
        reference: MediaAttachmentReferenceFfi,
    ) {
        val snaps = mutableListOf<Int>()
        val writer = recordingMediaWriter(snaps)
        val coordinator = ConversationScrollCoordinator(writer, ConversationScrollMode.ReadingHistory("old", 0))
        val queued =
            checkNotNull(
                controller.queueAttachments(
                    List(count) { PendingAttachment(byteArrayOf(1, 2, 3, 4), reference.mediaType, reference.fileName) },
                    "hello",
                ),
            )
        var reveal: kotlinx.coroutines.Job? = null
        controller.uploadQueued(queued, onDurablyAccepted = {
            reveal =
                launch {
                    assertTrue(
                        coordinator.revealSentAtLiveTail(controller, awaitFrame = {
                            val pending = controller.timeline.single().record
                            applyProjection(
                                controller,
                                projectedMediaMessage(pending.recordedAt, reference).copy(
                                    media = MessageAttachments.acceptedOutcomes(List(count) { reference }),
                                ),
                            )
                        }),
                    )
                }
        })
        checkNotNull(reveal).join()
        assertEquals(listOf(0), snaps)
        assertTrue(coordinator.isFollowingTail)
        assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
    }

    /** Rejects animation so an intermediate glide cannot masquerade as a correct final position. */
    private fun recordingMediaWriter(snaps: MutableList<Int>): ConversationScrollWriter =
        object : ConversationScrollWriter {
            override val firstVisibleItemIndex: Int = 0

            override suspend fun scrollToItem(
                index: Int,
                scrollOffset: Int,
            ) {
                snaps += index
            }

            override suspend fun animateScrollToItem(
                index: Int,
                scrollOffset: Int,
            ) = error("send must snap")
        }

    @Test
    fun cancellationBeforeNativeMediaAdmissionSkipsMarmotCall() =
        assertDraftlessMediaUsesTokenBoundNativeAdmission(
            mediaType = "image/jpeg",
            fileName = "photo.jpg",
            cancelBeforeUpload = true,
        )

    @Test
    fun cancellationDuringUploadPreventsMediaPublication() =
        runTest {
            val uploadStarted = CompletableDeferred<Unit>()
            val finishUpload = CompletableDeferred<Unit>()
            var publishCalls = 0
            val reference = mediaReference()
            val controller =
                ConversationController(
                    appState = mediaSendReconciliationAppState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ ->
                        uploadStarted.complete(Unit)
                        finishUpload.await()
                        uploadResult(reference)
                    },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ ->
                        publishCalls += 1
                        acceptedPendingSummary()
                    },
                )
            controller.retryMembers()
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    controller.sendAttachments(
                        attachments =
                            listOf(
                                PendingAttachment(
                                    plaintextBytes = byteArrayOf(1, 2, 3, 4),
                                    mediaType = "image/jpeg",
                                    fileName = "photo.jpg",
                                ),
                            ),
                        caption = "cancel upload",
                    )
                }
            uploadStarted.await()
            val pending = controller.timeline.single().record
            assertEquals(true, controller.deleteMessage(pending, presentFailure = false))
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            finishUpload.complete(Unit)
            send.await()
            assertEquals(0, publishCalls)
            assertEquals(emptyList<TimelineMessage>(), controller.timeline)
            assertEquals(emptyList<PendingAttachment>(), controller.pendingAttachmentsList(pending.messageIdHex))
        }

    /** Exercises the production voice-note path without an injected publisher or uploader. */
    @Test
    fun draftlessVoiceNoteUsesTokenBoundNativeAdmission() =
        assertDraftlessMediaUsesTokenBoundNativeAdmission(mediaType = "audio/ogg", fileName = "voice-note.ogg")

    /** Exercises the production contact-share path without an injected publisher or uploader. */
    @Test
    fun draftlessContactShareUsesTokenBoundNativeAdmission() =
        assertDraftlessMediaUsesTokenBoundNativeAdmission(mediaType = "text/vcard", fileName = "contact.vcf")

    @Test
    fun acceptedPendingReturnSettlesAProjectionThatArrivedFirstAndReleasesUploadState() =
        runTest {
            val appState = mediaSendReconciliationAppState()
            val chatsController = attachedChatsController(appState)
            val reference = mediaReference()
            lateinit var controller: ConversationController
            lateinit var optimisticKey: String
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ -> uploadResult(reference) },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ ->
                        val optimistic = controller.timeline.single()
                        optimisticKey = optimistic.id
                        applyProjection(
                            controller,
                            projectedMediaMessage(recordedAt = optimistic.record.recordedAt, reference = reference),
                        )
                        acceptedPendingSummary()
                    },
                )
            controller.retryMembers()
            controller.sendAttachments(
                attachments =
                    listOf(
                        PendingAttachment(
                            plaintextBytes = byteArrayOf(1, 2, 3, 4),
                            mediaType = "image/jpeg",
                            fileName = "photo.jpg",
                        ),
                    ),
                caption = "hello",
            )
            chatsController.setChatListVisible(true)
            val confirmedPreview =
                chatsController.items
                    .single()
                    .projection
                    ?.lastMessage
            assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
            assertEquals(
                emptyList<PendingAttachment>(),
                controller.pendingAttachmentsList(optimisticKey.removePrefix("msg:")),
            )
            assertFalse(optimisticKey in appState.activeUploadKeys(ACCOUNT_REF, GROUP_ID))
            assertEquals(CONFIRMED_MESSAGE_ID, confirmedPreview?.messageIdHex)
            assertEquals(ChatListMessageDeliveryStateFfi.DELIVERED, confirmedPreview?.deliveryState)
        }

    /** A composer media send records its accepted, upload and publish phases in the local performance trace. */
    @Test
    fun composerMediaSendRecordsItsUploadAndPublishPhases() =
        runTest {
            PerformanceDiagnostics.stop()
            assumeTrue(PerformanceDiagnostics.start().active)
            try {
                val reference = mediaReference()
                val controller =
                    ConversationController(
                        appState = mediaSendReconciliationAppState(),
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                        mediaUploader = { _, _, _ -> uploadResult(reference) },
                        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                        mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
                    )
                controller.retryMembers()
                controller.sendAttachments(
                    attachments = listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), "image/jpeg", "photo.jpg")),
                    caption = null,
                )
                val phases =
                    PerformanceDiagnostics
                        .exportLines()
                        .filter { " op=media_send " in it }
                        .map { it.substringAfter(" phase=").substringBefore(' ') }
                // The send's own phases, before the acceptance bookkeeping that follows them.
                assertEquals(
                    listOf(
                        "accepted",
                        "optimistic_shown",
                        "media_upload_start",
                        "media_upload_return",
                        "media_publish_start",
                        "media_publish_return",
                    ),
                    phases.take(6),
                )
            } finally {
                PerformanceDiagnostics.stop()
            }
        }

    /**
     * A queued video keeps the bytes its poster is drawn from until the confirmed bubble owns it.
     *
     * The optimistic bubble has no materialized file to read a frame out of, so the retained upload
     * bytes are the only poster source it has. They must survive the whole send — including a failed
     * upload and its retry — and the confirmed key must be seeded from them before they are released,
     * so the poster never blinks out at the handover (#2732).
     */
    @Test
    fun pendingVideoKeepsItsPosterSourceAcrossRetryUntilTheConfirmedBubbleTakesOver() =
        assertVideoSurvivesUploadRefusal(IllegalStateException("upload interrupted"))

    /** MDK can refuse staging before upload; the same retained attachment must remain available for a later retry. */
    @Test
    fun storageFullSendKeepsItsAttachmentUntilRetrySucceeds() {
        assertVideoSurvivesUploadRefusal(MarmotKitException.StorageFull("synthetic native reserve"))
    }

    /** Drives refusal and retry through the real controller, retaining the pending bytes until publication succeeds. */
    @Suppress("LongMethod") // One send, one failure and one retry belong in a single ordered flow.
    private fun assertVideoSurvivesUploadRefusal(refusal: Throwable) =
        runTest {
            val appState = mediaSendReconciliationAppState()
            attachedChatsController(appState)
            val reference = mediaReference()
            var uploadAttempts = 0
            lateinit var controller: ConversationController
            var retainedDuringPublish: List<PendingAttachment> = emptyList()
            controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ ->
                        uploadAttempts += 1
                        if (uploadAttempts == 1) throw refusal else uploadResult(reference)
                    },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ ->
                        val optimistic = controller.timeline.single()
                        retainedDuringPublish = controller.pendingAttachmentsList(optimistic.record.messageIdHex)
                        applyProjection(
                            controller,
                            projectedMediaMessage(recordedAt = optimistic.record.recordedAt, reference = reference),
                        )
                        acceptedPendingSummary()
                    },
                )
            controller.retryMembers()
            controller.sendAttachments(attachments = listOf(pendingVideo()), caption = null)
            val failedMessage = controller.timeline.single()
            assertEquals(MessageStatus.Failed, failedMessage.status)
            assertTrue("a refused upload must not publish", retainedDuringPublish.isEmpty())
            assertEquals(
                "a failed upload must keep the bytes the poster is drawn from",
                listOf(VIDEO_MEDIA_TYPE),
                controller.pendingAttachmentsList(failedMessage.record.messageIdHex).map { it.mediaType },
            )
            controller.retryFailedSend(failedMessage)
            assertEquals(2, uploadAttempts)
            assertEquals(
                "the retry must reuse the retained bytes rather than the picker's Uri",
                listOf(VIDEO_MEDIA_TYPE),
                retainedDuringPublish.map { it.mediaType },
            )
            assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
            assertEquals(
                "the confirmed bubble must own the poster source before the pending copy is released",
                VIDEO_BYTES.toList(),
                appState.cachedMediaPlaintext(mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 0))?.toList(),
            )
            assertEquals(emptyList<PendingAttachment>(), controller.pendingAttachmentsList(CONFIRMED_MESSAGE_ID))
        }

    /** A voice reply carries one exact target in its pending row and token-bound native draft admission. */
    @Test
    fun voiceReplyKeepsOriginalTargetWhenSelectionChangesDuringUpload() =
        assertDraftlessMediaUsesTokenBoundNativeAdmission("audio/mp4", "voice.m4a", replyTarget = POLL_MESSAGE_ID)
}

/** What an explicit Retry recovers that automatic loading keeps out (#4902). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationAttachmentRetryRecoveryTest {
    /**
     * A Retry tap lifts the decode quarantine of the content it retries, while other content stays quarantined against
     * automatic crash loops. A card's native state read lasts until the media cache changes or the user retries.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aRetryLiftsItsContentsRefusalAndReadsItsStateAgain() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val reads = AtomicInteger()
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("test", retryRecoveryBoundary(reads)))
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    markdownParser = { emptyMarkdownDocument() },
                )
            val ledger = MediaRefusalLedger()
            val retriedKey = "decode:512:0:" + mediaReference().plaintextSha256
            val otherKey = "decode:512:0:" + "d".repeat(64)
            ledger.refuse(retriedKey, Long.MAX_VALUE)
            ledger.refuse(otherKey, Long.MAX_VALUE)
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                val firstRead = reads.get()
                controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                assertEquals("an unchanged cache keeps the read", firstRead + 1, reads.get())
                state.removeMediaMemoryCacheEntry("evicted elsewhere")
                controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                assertEquals("a cache change reads MDK again", firstRead + 2, reads.get())

                val accepted = CompletableDeferred<Unit>()
                val retrying =
                    controller.retryAttachmentTransfer(
                        CONFIRMED_MESSAGE_ID,
                        0,
                        onAccepted = { accepted.complete(Unit) },
                        onFailure = { accepted.completeExceptionally(it) },
                    )
                assertTrue(retrying)
                accepted.await()
                assertFalse("the retried content decodes again", ledger.refused(retriedKey, 0L))
                assertTrue("other content stays quarantined", ledger.refused(otherKey, 0L))
                val afterRetry = reads.get()
                controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                assertEquals("the retried card reads MDK again", afterRetry + 1, reads.get())
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * A state read MDK is still answering when the user taps Retry is dropped: the card neither shows nor keeps the
     * phase from before the Retry, and its next read asks MDK again (#4902).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aReadOvertakenByARetryIsDropped() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val reads = AtomicInteger()
            val onRead = AtomicReference<(() -> Unit)?>(null)
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("test", retryRecoveryBoundary(reads, onRead)))
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    markdownParser = { emptyMarkdownDocument() },
                )
            val answering = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                applyProjection(controller, projectedMediaMessage(1u, mediaReference()))
                onRead.set {
                    answering.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                val overtaken = async { controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0) }
                assertTrue(withContext(Dispatchers.IO) { answering.await(5, TimeUnit.SECONDS) })
                check(controller.retryAttachmentTransfer(CONFIRMED_MESSAGE_ID, 0, onAccepted = {}, onFailure = {}))
                release.countDown()
                assertNull("the overtaken read is dropped", overtaken.await())
                // Only the overtaken read answers PAUSED. MDK answers FAILED before the Retry reaches it, QUEUED after.
                val next = controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                assertTrue(
                    "the next read asks MDK again, got $next",
                    next == AttachmentTransferStateFfi.FAILED || next == AttachmentTransferStateFfi.QUEUED,
                )
            } finally {
                release.countDown()
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * A native boundary whose one attachment failed, counting each state read in [reads] and running [onRead] once in
     * the next one, which alone answers PAUSED. A Retry is admitted and queues the attachment again, as MDK does.
     */
    private fun retryRecoveryBoundary(
        reads: AtomicInteger,
        onRead: AtomicReference<(() -> Unit)?> = AtomicReference(null),
    ): MarmotInterface {
        var nativeState = AttachmentTransferStateFfi.FAILED
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "toString" -> "retry-recovery-boundary"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "attachmentLocalAssets" -> listOf(localAssetFixture(null, 0u))
                "attachmentTransferSnapshot" -> {
                    reads.incrementAndGet()
                    val held = onRead.getAndSet(null)?.also { it() }
                    val answer = if (held != null) AttachmentTransferStateFfi.PAUSED else nativeState
                    AttachmentTransferSnapshotFfi(
                        listOf(
                            AttachmentTransferStatusFfi("native-job", answer, null, 1u, 0u, null, null),
                        ),
                    )
                }
                "downloadAttachmentAgain" -> {
                    nativeState = AttachmentTransferStateFfi.QUEUED
                    "new-job"
                }
                else -> error("Unexpected retry call: $name")
            }
        } as MarmotInterface
    }
}

/**
 * A composer upload keeps its Blossom transfer outside the chat's group commit lock (#4900): other sends take the
 * lock while the bytes are on the network, and Cancel returns at once instead of waiting for the upload to end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerUploadCommitLockTest {
    /** While a draft-less voice note uploads, another commit for the chat (a text send, a reaction) takes the lock. */
    @Test
    fun inMemoryUploadLeavesTheCommitLockFreeWhileOnTheNetwork() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                fixture.whileUploading(this) {
                    val tookLock =
                        withTimeoutOrNull(COMMIT_LOCK_WAIT_MILLIS) {
                            fixture.appState.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { true }
                        }
                    assertEquals("another send must not wait for the upload", true, tookLock)
                }
                assertEquals(1, fixture.calls.count { it == "sendPreparedMediaWithClientToken" })
                assertEquals(MessageStatus.Pending, fixture.status())
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /**
     * While a voice note's bytes are on the network, a text message is durably accepted and a reaction on another
     * message is published, both before the voice note is admitted (#4900). Native calls run on the test scheduler,
     * so the bound measures waiting behind the upload, not a slow worker thread.
     */
    @Test
    fun aTextAndAReactionDuringTheUploadGoOutAtOnce() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture(UnconfinedTestDispatcher(testScheduler))
            applyProjection(fixture.controller, reactionTargetMessage())
            val target = fixture.controller.timeline.single { it.record.messageIdHex == REACTION_TARGET_ID }
            try {
                fixture.whileUploading(this) {
                    var durable = false
                    val sent =
                        withTimeoutOrNull(COMMIT_LOCK_WAIT_MILLIS) {
                            fixture.controller.send("on its way", onDurablyAccepted = { durable = true })
                            fixture.controller.toggleReaction("👍", target.record)
                            true
                        }
                    assertEquals("the text and reaction must not wait for the upload", true, sent)
                    assertTrue("the text is durably accepted", durable)
                    assertTrue("the reaction is published", "reactToMessage" in fixture.calls)
                    assertFalse("the voice note still uploads", "sendPreparedMediaWithClientToken" in fixture.calls)
                }
                assertEquals(1, fixture.calls.count { it == "sendPreparedMediaWithClientToken" })
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /**
     * Switching to another signed-in account while a voice note's bytes are on the network lets the send finish for
     * the account that started it (#5666), without seeding that account's plaintext into the new session's caches.
     */
    @Test
    fun anAccountSwitchDuringTheUploadStillSendsForTheStartingAccount() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                val send = async { fixture.controller.uploadQueued(fixture.seeded) }
                val upload = fixture.parked.await()
                fixture.appState.switchMediaSessionForTest("bob")
                upload.finish()
                send.join()

                assertFalse("the switch leaves the send running", send.isCancelled)
                assertTrue("the upload is admitted", "sendPreparedMediaWithClientToken" in fixture.calls)
                assertEquals(MessageStatus.Pending, fixture.status())
                assertEquals(emptySet<String>(), fixture.appState.mediaMemoryCacheKeysSnapshot())
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /** An upload failing on the active account keeps its Failed row and shows its send-failure notice. */
    @Test
    fun anUploadFailingOnTheActiveAccountShowsItsNotice() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                val send = async { fixture.controller.uploadQueued(fixture.seeded) }
                fixture.parked.await().fail(IllegalStateException("upload lost"))
                send.join()

                assertEquals(MessageStatus.Failed, fixture.status())
                assertNotNull("the active account sees its failure", fixture.appState.toast)
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /** An upload failing after an account switch keeps its Failed row and raises no notice over the new account. */
    @Test
    fun anUploadFailingAfterAnAccountSwitchShowsNoNoticeOnTheNewAccount() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                val send = async { fixture.controller.uploadQueued(fixture.seeded) }
                val upload = fixture.parked.await()
                fixture.appState.switchMediaSessionForTest("bob")
                upload.fail(IllegalStateException("upload lost"))
                send.join()

                assertEquals(MessageStatus.Failed, fixture.status())
                assertNull("bob sees no notice for the other account's send", fixture.appState.toast)
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /** Cancel on an in-memory upload still on the network returns at once, and its late return admits nothing. */
    @Test
    fun cancellingAnUploadOnTheNetworkReturnsAtOnceAndAdmitsNothing() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                fixture.whileUploading(this) {
                    val pending = fixture.pendingRecord()
                    val cancelled =
                        withTimeoutOrNull(COMMIT_LOCK_WAIT_MILLIS) {
                            fixture.controller.deleteMessage(pending, presentFailure = false)
                        }
                    assertEquals("Cancel must not wait for the upload", true, cancelled)
                    assertEquals(emptyList<TimelineMessage>(), fixture.controller.timeline)
                }
                assertFalse(fixture.calls.contains("sendPreparedMediaWithClientToken"))
                assertEquals(emptyList<TimelineMessage>(), fixture.controller.timeline)
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }

    /**
     * A draft-less voice note is admitted as its own snapshot even when, during its upload, the draft comes to hold
     * an attachment of the same name and type: that newer draft is neither saved over nor consumed.
     */
    @Test
    fun aDraftSavedDuringADraftlessUploadIsLeftAlone() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                fixture.whileUploading(this) { fixture.draft.set(describingDraft(fixture.reference)) }

                assertEquals(1, fixture.calls.count { it == "sendPreparedMediaWithClientToken" })
                val draftWrites =
                    fixture.calls.filter { it.startsWith("saveMessageDraft") || it.startsWith("sendMessageDraft") }
                assertEquals("the newer draft is neither saved over nor consumed", emptyList<String>(), draftWrites)
                assertEquals(MessageStatus.Pending, fixture.status())
            } finally {
                finishMediaFixture(fixture.controller, fixture.appState)
                Dispatchers.resetMain()
            }
        }
}

/** Virtual time a lock taker waits before the test calls it blocked behind the upload. */
private const val COMMIT_LOCK_WAIT_MILLIS = 5_000L

/** The message id MDK gives the text the test sends during the upload. */
private val TEXT_MESSAGE_ID = "7e".repeat(32)

/** A confirmed message the test reacts to during the upload, and the id MDK gives that reaction. */
private val REACTION_TARGET_ID = "5a".repeat(32)
private val REACTION_MESSAGE_ID = "5b".repeat(32)

/** The confirmed, received text message the reaction targets. */
private fun reactionTargetMessage(): TimelineMessageRecordFfi =
    requireNotNull(projectedTimelineMessage(timelineAppMessage(REACTION_TARGET_ID)).projected)
        .copy(groupIdHex = GROUP_ID)

/** A controller with one queued draft-less voice note whose native upload parks until the test finishes it. */
private class ParkedUploadFixture(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
    val seeded: ConversationController.QueuedAttachmentSend,
    val calls: MutableList<String>,
    val parked: CompletableDeferred<ParkedNativeUpload>,
    val reference: MediaAttachmentReferenceFfi,
    val draft: AtomicReference<SelectedMessageDraftFfi?>,
) {
    /** The status of the send's single bubble. */
    fun status(): MessageStatus = controller.timeline.single().status

    /** The record of the send's single bubble. */
    fun pendingRecord(): AppMessageRecordFfi = controller.timeline.single().record
}

/** A non-reply draft whose single attachment has [reference]'s name and type, as a newly staged one would. */
private fun describingDraft(reference: MediaAttachmentReferenceFfi): SelectedMessageDraftFfi {
    val attachment =
        SelectedMessageDraftAttachmentFfi(
            "newer",
            reference.fileName,
            reference.mediaType,
            4uL,
            null,
            null,
            null,
            emptyList(),
        )
    return SelectedMessageDraftFfi(
        mediaReplyRevisionStub(),
        SelectedMessageDraftContentFfi(GROUP_ID, "", null, listOf(attachment), 1L, 1L),
    )
}

/**
 * Starts the queued send, waits until its native upload is parked on the network, and runs [whileParked] meanwhile.
 * The upload then finishes, even when [whileParked] fails, and this waits for the send so it never hangs the test.
 */
private suspend fun ParkedUploadFixture.whileUploading(
    scope: CoroutineScope,
    whileParked: suspend () -> Unit,
) {
    val send = scope.async { controller.uploadQueued(seeded) }
    val upload = parked.await()
    try {
        whileParked()
    } finally {
        upload.finish()
        send.await()
    }
}

/**
 * Builds a [ParkedUploadFixture] on the production upload and admission path, with no uploader or publisher seam.
 * [marmotIoDispatcher] runs native calls, the test scheduler's when a test times them on virtual time.
 */
private suspend fun parkedUploadFixture(marmotIoDispatcher: CoroutineDispatcher = Dispatchers.IO): ParkedUploadFixture {
    val calls = CopyOnWriteArrayList<String>()
    val parked = CompletableDeferred<ParkedNativeUpload>()
    val draft = AtomicReference<SelectedMessageDraftFfi?>(null)
    val reference = mediaReference().copy(fileName = "voice-note.ogg", mediaType = "audio/ogg")
    val appState = mediaSendReconciliationAppState(marmotIoDispatcher)
    WhiteNoiseAppState::class.java
        .getDeclaredField("marmotRuntime")
        .apply { isAccessible = true }
        .set(appState, AppMarmotRuntime("test", parkingUploadBoundary(reference, calls, parked, draft)))
    val controller =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
            markdownParser = { emptyMarkdownDocument() },
        )
    controller.retryMembers()
    assertTrue("The fixture must admit media before testing its upload", controller.canSendMessages)
    val seeded =
        checkNotNull(
            controller.queueAttachments(
                listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), reference.mediaType, reference.fileName)),
                caption = null,
                replyTarget = null,
            ),
        )
    return ParkedUploadFixture(appState, controller, seeded, calls, parked, reference, draft)
}

/** A native upload parked on the network; [finish] returns its references the way MDK's upload call would. */
private class ParkedNativeUpload(
    private val caller: Continuation<Any?>,
    private val submission: MediaUploadSubmissionFfi,
) {
    private val finished = AtomicBoolean(false)

    /** Resumes the suspended upload call with its result, once; later calls do nothing. */
    fun finish() {
        if (finished.compareAndSet(false, true)) caller.resumeWith(Result.success(submission))
    }

    /** Fails the suspended upload call with [error], once, as a lost Blossom transfer would. */
    fun fail(error: Throwable) {
        if (finished.compareAndSet(false, true)) caller.resumeWith(Result.failure(error))
    }
}

/**
 * The native boundary of a non-reply composer send whose selected draft is [draft], none at first. Its upload suspends
 * until the test finishes it, as a slow Blossom transfer would, and admits the message only when asked to
 * (`send = true`), as MDK does.
 */
private fun parkingUploadBoundary(
    reference: MediaAttachmentReferenceFfi,
    calls: MutableList<String>,
    parked: CompletableDeferred<ParkedNativeUpload>,
    draft: AtomicReference<SelectedMessageDraftFfi?>,
): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        val name = method.name.substringBefore('-')
        calls += name
        when (name) {
            "toString" -> "parking-upload-boundary"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "localSendStatus" -> null
            "selectedMessageDraft" -> draft.get()
            "uploadMediaWithClientToken" -> {
                val request = args!![2] as MediaUploadRequestFfi
                val token = args[3] as String
                val upload = MediaUploadResultFfi(listOf(MediaUploadAttachmentResultFfi(reference, 4uL)), null)
                val acceptance = if (request.send) LocalSendAcceptanceFfi(token, CONFIRMED_MESSAGE_ID) else null

                @Suppress("UNCHECKED_CAST")
                val caller = args.last() as Continuation<Any?>
                parked.complete(ParkedNativeUpload(caller, MediaUploadSubmissionFfi(upload, acceptance)))
                COROUTINE_SUSPENDED
            }
            "sendPreparedMediaWithClientToken" -> {
                assertEquals("the send publishes for the starting account", ACCOUNT_REF, args!![0])
                assertEquals("the send publishes to the starting group", GROUP_ID, args[1])
                assertNull("a draft-less send consumes no draft", args[5])
                LocalSendAcceptanceFfi(args[4] as String, CONFIRMED_MESSAGE_ID)
            }
            "sendTextWithClientToken" -> LocalSendAcceptanceFfi(args!![3] as String, TEXT_MESSAGE_ID)
            "reactToMessage" ->
                SendSummaryFfi(
                    published = 1u,
                    messageIds = listOf(REACTION_MESSAGE_ID),
                    acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                    maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
                )
            else -> error("Unexpected Marmot call: $name")
        }
    } as MarmotInterface
