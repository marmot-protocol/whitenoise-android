package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.minimalMp4Header
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollCoordinator
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollMode
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollWriter
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPick
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.media.FILE_BACKED_ATTACHMENT_MAX_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.FileBackedSendLimits
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.uploadSourcesDirectory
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationMediaSendReconciliationIntegrationTest {
    /** A cancelled fixture waits for controller and mutation cleanup before releasing Main. */
    @OptIn(ExperimentalCoroutinesApi::class)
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
    @OptIn(ExperimentalCoroutinesApi::class)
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
                        "attachmentLocalAssets" -> listOf(AttachmentLocalAssetFfi(null, 0u))
                        "attachmentTransferSnapshot" ->
                            AttachmentTransferSnapshotFfi(
                                listOf(AttachmentTransferStatusFfi("native-job", nativeState, 1u, 0u, null, null)),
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
    @OptIn(ExperimentalCoroutinesApi::class)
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
        assertEquals(
            CONFIRMED_MESSAGE_ID,
            controller.timeline
                .single()
                .record.messageIdHex,
        )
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
        assertDraftlessMediaUsesTokenBoundNativeAdmission(
            mediaType = "audio/ogg",
            fileName = "voice-note.ogg",
        )

    /** Exercises the production contact-share path without an injected publisher or uploader. */
    @Test
    fun draftlessContactShareUsesTokenBoundNativeAdmission() =
        assertDraftlessMediaUsesTokenBoundNativeAdmission(
            mediaType = "text/vcard",
            fileName = "contact.vcf",
        )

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
                            projectedMediaMessage(
                                recordedAt = optimistic.record.recordedAt,
                                reference = reference,
                            ),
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
            assertEquals(
                CONFIRMED_MESSAGE_ID,
                controller.timeline
                    .single()
                    .record.messageIdHex,
            )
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
                            projectedMediaMessage(
                                recordedAt = optimistic.record.recordedAt,
                                reference = reference,
                            ),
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
            assertEquals(
                CONFIRMED_MESSAGE_ID,
                controller.timeline
                    .single()
                    .record.messageIdHex,
            )
            assertEquals(
                "the confirmed bubble must own the poster source before the pending copy is released",
                VIDEO_BYTES.toList(),
                appState
                    .cachedMediaPlaintext(mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 0))
                    ?.toList(),
            )
            assertEquals(
                emptyList<PendingAttachment>(),
                controller.pendingAttachmentsList(CONFIRMED_MESSAGE_ID),
            )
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
                state.attachmentUserActions.pendingRetries.first { it.isEmpty() }
                val beforeNext = reads.get()
                controller.attachmentNativeState(CONFIRMED_MESSAGE_ID, 0)
                assertEquals("the next read asks MDK again", beforeNext + 1, reads.get())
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
     * the next one. A Retry is admitted and queues the attachment again, as MDK does.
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
                "attachmentLocalAssets" -> listOf(AttachmentLocalAssetFfi(null, 0u))
                "attachmentTransferSnapshot" -> {
                    reads.incrementAndGet()
                    onRead.getAndSet(null)?.invoke()
                    AttachmentTransferSnapshotFfi(
                        listOf(
                            AttachmentTransferStatusFfi("native-job", nativeState, 1u, 0u, null, null),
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

/** Covers which publish failures make a composer media Retry upload again (mdk#2891). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationMediaPublishRefusalRetryTest {
    /** A stale-epoch refusal uploads the retained bytes again on Retry instead of resending the refused references. */
    @Test
    fun staleEpochRefusalUploadsAgainOnRetry() {
        assertPublishRefusalRetry(
            MarmotKitException.MediaReferenceStaleEpoch(sourceEpoch = 2uL, currentEpoch = 2uL),
            expectedUploads = 2,
        )
    }

    /** Any other publish failure keeps the uploaded references, so Retry publishes them without uploading again. */
    @Test
    fun otherPublishFailureReusesUploadedReferencesOnRetry() {
        assertPublishRefusalRetry(IllegalStateException("relay unavailable"), expectedUploads = 1)
    }

    /** Fails the first publish with [refusal], retries once, and checks how many uploads the whole send took. */
    private fun assertPublishRefusalRetry(
        refusal: Throwable,
        expectedUploads: Int,
    ) = runTest {
        val appState = mediaSendReconciliationAppState()
        attachedChatsController(appState)
        val reference = mediaReference()
        var uploadAttempts = 0
        var publishAttempts = 0
        lateinit var controller: ConversationController
        controller =
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                groupRosterReader = { _, _ -> authoritativeRoster() },
                mediaUploader = { _, _, _ ->
                    uploadAttempts += 1
                    uploadResult(reference)
                },
                mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                mediaPublisher = { _, _, _, _ ->
                    publishAttempts += 1
                    if (publishAttempts == 1) throw refusal
                    val optimistic = controller.timeline.single()
                    applyProjection(
                        controller,
                        projectedMediaMessage(
                            recordedAt = optimistic.record.recordedAt,
                            reference = reference,
                        ),
                    )
                    acceptedPendingSummary()
                },
            )

        controller.retryMembers()
        controller.sendAttachments(attachments = listOf(pendingVideo()), caption = null)

        val failedMessage = controller.timeline.single()
        assertEquals(MessageStatus.Failed, failedMessage.status)
        controller.retryFailedSend(failedMessage)

        assertEquals(2, publishAttempts)
        assertEquals(expectedUploads, uploadAttempts)
        assertEquals(
            CONFIRMED_MESSAGE_ID,
            controller.timeline
                .single()
                .record.messageIdHex,
        )
    }
}

/** One queued video whose retained bytes stand in for a real clip's poster source. */
private fun pendingVideo() =
    PendingAttachment(
        plaintextBytes = VIDEO_BYTES,
        mediaType = VIDEO_MEDIA_TYPE,
        fileName = "clip.mp4",
        dim = "1280x720",
    )

/** Covers native echo ordering while host-only thumbnail decoding suspends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationMediaSendReconciliationThumbnailTest {
    /** A native echo during asynchronous thumbnail preparation must inherit the pending row identity. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun nativeEchoDuringThumbnailDecodeKeepsPendingPresentationIdentity() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val reference = mediaReference()
            lateinit var controller: ConversationController
            var pendingId = ""
            controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ -> uploadResult(reference) },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ -> requireNotNull(uploadResult(reference).sent) },
                    mediaThumbnailDecoder = { _, _ ->
                        val original = controller.timeline.single()
                        pendingId = original.presentationId
                        val projection =
                            projectedMediaMessage(original.record.recordedAt, reference)
                                .copy(clientToken = original.record.messageIdHex)
                        controller.testRefreshCurrentTimeline(ACCOUNT_REF) {
                            TimelinePageFfi(listOf(projection), false, false)
                        }
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                        assertEquals(pendingId, controller.timeline.single().presentationId)
                        null
                    },
                )
            try {
                controller.retryMembers()
                controller.sendAttachments(
                    listOf(PendingAttachment(VIDEO_BYTES, VIDEO_MEDIA_TYPE, "clip.mp4", "1280x720")),
                    null,
                )
                assertTrue(pendingId.isNotEmpty())
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                assertEquals(pendingId, controller.timeline.single().presentationId)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A just-sent photo's poster decodes in the outgoing domain its attachment names, that of the draft it was sent
     * from, whatever draft is current by then. The poster retires nothing: its draft's worker retires once the send
     * that owns it has ended.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun justSentPosterDecodesInItsSentDraftsDomain() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val reference = mediaReference()
            val recorder = PosterDomainRecorder()
            IsolatedMediaDecoder.installTestTransport(recorder)
            val controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ -> uploadResult(reference) },
                    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
                    mediaPublisher = { _, _, _, _ -> requireNotNull(uploadResult(reference).sent) },
                )
            try {
                controller.retryMembers()
                val sentDraft = MediaTrustDomain.outgoing(ACCOUNT_REF, GROUP_ID, "sent-draft")
                controller.sendAttachments(
                    listOf(PendingAttachment(PHOTO_BYTES, "image/png", "photo.png", "1x1", outgoingDomain = sentDraft)),
                    null,
                )
                assertNotEquals(sentDraft, controller.outgoingMediaTrustDomain(PHOTO_PICK))
                assertEquals(listOf(sentDraft), recorder.decoded.toList())
                assertEquals(emptyList<MediaTrustDomain>(), recorder.retired.toList())
            } finally {
                IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}

/** A projection arriving before upload returns must not leave an own attachment only in trim-eligible L1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationMediaEarlyProjectionCacheTest {
    /** The authoritative ciphertext tag is applied after the early echo, before retained upload bytes are released. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Suppress("LongMethod") // One ordered upload/echo/trim/reopen sequence owns all temporary resources.
    @Test
    fun earlyProjectionRegistersHostCopyWhenUploadReturns() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val root = Files.createTempDirectory("early-media-cache").toFile()
            val keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
            val disk = DiskByteCache(root, 1024L * 1024L, keyProvider)
            val state = mediaSendReconciliationAppState()
            WhiteNoiseAppState::class.java
                .getDeclaredField("diskMediaCache")
                .apply { isAccessible = true }
                .set(state, disk)
            val reference = mediaReference()
            val bytes = byteArrayOf(1, 2, 3, 4)
            val key = mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 0)
            lateinit var controller: ConversationController
            controller =
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    mediaUploader = { _, _, _ ->
                        val optimistic = controller.timeline.single()
                        applyProjection(controller, projectedMediaMessage(optimistic.record.recordedAt, reference))
                        assertEquals(bytes.toList(), state.cachedMediaPlaintext(key)?.toList())
                        assertFalse("an untagged echo must not publish durable bytes", disk.contains(key))
                        uploadResult(reference)
                    },
                    mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
                )
            try {
                controller.retryMembers()
                controller.sendAttachments(
                    listOf(PendingAttachment(bytes, reference.mediaType, reference.fileName)),
                    "hello",
                )
                state.outgoingAttachmentCachePublications.await(key)
                state.trimPresentationMemory(PresentationMemoryTrim.EMPTY)
                assertNull(state.cachedMediaPlaintext(key))
                val reopened = DiskByteCache(root, 1024L * 1024L, keyProvider)
                val retained = withContext(Dispatchers.IO) { reopened.get(key) }
                assertEquals(bytes.toList(), retained?.toList())
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                assertTrue(state.activeUploadKeys(ACCOUNT_REF, GROUP_ID).isEmpty())
            } finally {
                try {
                    finishMediaFixture(controller, state)
                } finally {
                    root.deleteRecursively()
                    Dispatchers.resetMain()
                }
            }
        }
}

/**
 * Joins every fixture-owned IO handoff before resetting Main, including after timeout.
 */
internal suspend fun finishMediaFixture(
    controller: ConversationController,
    state: WhiteNoiseAppState,
) = withContext(NonCancellable) {
    val chats = state.chatsController
    val scopes = fixtureScopes(controller) + fixtureScopes(state) + (chats?.let(::fixtureScopes) ?: emptyList())
    controller.onCleared()
    chats?.onCleared()
    val jobs = scopes.map { it.coroutineContext.job }.distinct()
    jobs.forEach { it.cancel() }
    jobs.forEach { it.join() }
}

/** The fixture owns these standalone scopes; production disposal deliberately remains synchronous. */
private fun fixtureScopes(owner: Any): List<CoroutineScope> =
    owner.javaClass.declaredFields
        .filter { CoroutineScope::class.java.isAssignableFrom(it.type) }
        .mapNotNull { field -> field.apply { isAccessible = true }.get(owner) as CoroutineScope? }

/** Mounts the existing chat-list bridge so accepted media preview replacement remains observable. */
private fun attachedChatsController(appState: WhiteNoiseAppState): ChatsController =
    ChatsController(
        appState = appState,
        initialAccountRef = ACCOUNT_REF,
        memberSnapshotLoader = { _, _ -> emptyList() },
    ).also { chatsController ->
        appState.attachChatsController(chatsController)
        chatsController.setChatListVisible(false)
        chatsController.applyChatListRow(chatListRow())
    }

/** Delivers a canonical native timeline upsert through the production live-change path. */
private fun applyProjection(
    controller: ConversationController,
    message: TimelineMessageRecordFfi,
) {
    controller.testApplyLiveTimelineChanges(
        listOf(
            TimelineMessageChangeFfi.Upsert(
                trigger = TimelineUpdateTriggerFfi.NEW_MESSAGE,
                message = message,
            ),
        ),
    )
}

/** Returns a native upload result referencing one validated synthetic attachment. */
private fun uploadResult(reference: MediaAttachmentReferenceFfi) =
    MediaUploadResultFfi(
        attachments =
            listOf(
                MediaUploadAttachmentResultFfi(
                    reference = reference,
                    encryptedSizeBytes = 4uL,
                ),
            ),
        sent =
            SendSummaryFfi(
                published = 1u,
                messageIds = listOf(CONFIRMED_MESSAGE_ID),
                acceptDisposition = SendAcceptDispositionFfi.PUBLISHED,
                maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
            ),
    )

/** Represents durable acceptance without waiting for relay publication. */
private fun acceptedPendingSummary() =
    SendSummaryFfi(
        published = 0u,
        messageIds = listOf(CONFIRMED_MESSAGE_ID),
        acceptDisposition = SendAcceptDispositionFfi.ACCEPTED_PENDING,
        maintenanceDisposition = SendMaintenanceDispositionFfi.READY,
    )

/** Pins one immutable encrypted-media identity independent of its optimistic message ID. */
private fun mediaReference() =
    MediaAttachmentReferenceFfi(
        locators =
            listOf(
                MediaLocatorFfi(
                    kind = "blossom-v1",
                    value = "https://blossom.example/photo.jpg",
                ),
            ),
        ciphertextSha256 = "a".repeat(64),
        plaintextSha256 = "b".repeat(64),
        nonceHex = "c".repeat(24),
        fileName = "photo.jpg",
        mediaType = "image/jpeg",
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

/** Supplies the legacy media hint used by existing native-boundary fixtures. */
private fun mediaImetaTag() = MessageTagFfi(listOf("imeta", "m image/jpeg"))

/** Creates the authoritative media projection used to reconcile one optimistic send token. */
private fun projectedMediaMessage(
    recordedAt: ULong,
    reference: MediaAttachmentReferenceFfi,
) = TimelineMessageRecordFfi(
    agentItem = null,
    agentItemFirstEventMissing = false,
    clientToken = null,
    messageIdHex = CONFIRMED_MESSAGE_ID,
    sourceMessageIdHex = "d4".repeat(32),
    direction = "sent",
    groupIdHex = GROUP_ID,
    sender = ACCOUNT_ID,
    plaintext = "hello",
    contentTokens = emptyMarkdownDocument(),
    kind = 9uL,
    tags = listOf(mediaImetaTag()),
    timelineAt = recordedAt,
    receivedAt = recordedAt,
    replyToMessageIdHex = null,
    replyPreview = null,
    mediaJson = null,
    media = MessageAttachments.acceptedOutcomes(listOf(reference)),
    thread = null,
    poll = null,
    groupSystem = null,
    hasReports = false,
    edit = null,
    reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
    deleted = false,
    deletionSource = DeletionSourceFfi.UNKNOWN,
    deletedByMessageIdHex = null,
    invalidationStatus = null,
    sourceEpoch = null,
    retentionSeconds = null,
    retentionExpiresAt = null,
    sticker = null,
    importedFrom = null,
    recipientConfirmed = false,
    historyImportProvenance = null,
)

/** Builds a single account owner with process-local drafts and no real relay connection. */
internal fun mediaSendReconciliationAppState(marmotIoDispatcher: CoroutineDispatcher = Dispatchers.IO) =
    WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        marmotIoDispatcher = marmotIoDispatcher,
        draftStore = DraftStore(TestDraftPersistence()),
        accountIdHexResolver = { ACCOUNT_ID },
        accounts =
            listOf(
                AccountSummaryFfi(
                    label = ACCOUNT_REF,
                    accountIdHex = ACCOUNT_ID,
                    localSigning = true,
                    externalSigning = false,
                    signedOut = false,
                    running = true,
                    unlinked = false,
                ),
            ),
        activeAccountRef = ACCOUNT_REF,
    )

/** Provides authoritative self-membership for send-admission guards. */
private fun memberSnapshot() =
    GroupMemberSnapshot(
        listOf(
            AppGroupMemberRecordFfi(
                memberIdHex = ACCOUNT_ID,
                account = ACCOUNT_REF,
                local = true,
            ),
        ),
    )

/** Returns the native roster used to admit this account to media mutations. */
private fun authoritativeRoster() =
    GroupRosterFfi(
        groupIdHex = GROUP_ID,
        members =
            listOf(
                GroupMemberDetailsFfi(
                    memberIdHex = ACCOUNT_ID,
                    account = ACCOUNT_REF,
                    local = true,
                    isAdmin = true,
                    isSelf = true,
                    npub = "npub-$ACCOUNT_ID",
                    displayName = null,
                ),
            ),
        epoch = 1uL,
        rosterRevision = 1uL,
        selfMembership = SelfMembershipFfi.MEMBER,
        memberCount = 1u,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
    )

/** Provides a stable group generation for accepted sends and canonical replacement. */
private fun group() =
    AppGroupRecordFfi(
        groupIdHex = GROUP_ID,
        protocolProfile = AppProtocolProfileFfi.LEGACY,
        endpoint = "wss://relay.example",
        profilePresent = true,
        name = "Retry group",
        description = "",
        admins = listOf(ACCOUNT_ID),
        relays = listOf("wss://relay.example"),
        nostrGroupIdHex = "04".repeat(32),
        avatarUrl = null,
        avatarDim = null,
        avatarThumbhash = null,
        imageHashHex = null,
        encryptedMedia = encryptedMediaComponent(),
        disappearingMessageSecs = 0uL,
        archived = false,
        pendingConfirmation = false,
        unrecoverable = false,
        selfMembership = SelfMembershipFfi.MEMBER,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        disbanding = false,
        disbandRequest = null,
        disbanded = false,
        welcomerAccountIdHex = null,
        viaWelcomeMessageIdHex = null,
    )

/** Matches the existing encrypted-media capability expected by the upload path. */
private fun encryptedMediaComponent() =
    AppGroupEncryptedMediaComponentFfi(
        componentId = 0x8008u,
        component = "marmot.group.encrypted-media.v1",
        required = true,
        version = EncryptedMediaVersionFfi.V1,
        mediaFormat = "encrypted-media-v1",
        allowedLocatorKinds = listOf("blossom-v1"),
        defaultBlobEndpoints =
            listOf(
                AppBlobEndpointFfi(
                    locatorKind = "blossom-v1",
                    baseUrl = "https://blossom.example",
                ),
            ),
    )

/** Supplies the pre-send authoritative row for optimistic chat-list reconciliation. */
private fun chatListRow() =
    ChatListRowFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        unreadMentionCount = 0uL,
        unreadMention = false,
        groupIdHex = GROUP_ID,
        archived = false,
        pendingConfirmation = false,
        title = "Retry group",
        groupName = "Retry group",
        avatarUrl = null,
        avatar = null,
        lastMessage =
            ChatListMessagePreviewFfi(
                retentionSeconds = null,
                retentionExpiresAt = null,
                messageIdHex = "d4".repeat(32),
                sender = ACCOUNT_ID,
                senderDisplayName = null,
                plaintext = "before send",
                contentTokens = emptyMarkdownDocument(),
                kind = 9uL,
                timelineAt = 10uL,
                deleted = false,
                deletionSource = DeletionSourceFfi.UNKNOWN,
                attachmentKind = null,
                attachmentCount = 0u,
                groupSystem = null,
                deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                sticker = null,
            ),
        unreadCount = 0uL,
        hasUnread = false,
        firstUnreadMessageIdHex = null,
        lastReadMessageIdHex = null,
        lastReadTimelineAt = null,
        conversationCreatedAt = 0uL,
        activitySortAt = 10uL,
        updatedAt = 10uL,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        manuallyMarkedUnread = false,
        conversationKind = ChatConversationKindFfi.UNKNOWN,
        muted = false,
        mutedUntilMs = null,
        pinned = false,
        pinnedPosition = null,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
    )

/** Keeps media fixtures independent of asynchronous Markdown hydration. */
private fun emptyMarkdownDocument() =
    MarkdownDocumentFfi(
        truncated = false,
        blocks = emptyList(),
        blankLinesBefore = ByteArray(0),
    )

private class TestDraftPersistence : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

private const val ACCOUNT_REF = "alice"
private val ACCOUNT_ID = "a1".repeat(32)
private val GROUP_ID = "b2".repeat(32)
private val CONFIRMED_MESSAGE_ID = "c3".repeat(32)
private val POLL_MESSAGE_ID = "d1".repeat(32)
private const val VIDEO_MEDIA_TYPE = "video/mp4"
private val VIDEO_BYTES = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109)
private const val PHOTO_PICK = "slot-photo"
private val PHOTO_BYTES = byteArrayOf(1, 2, 3, 4)

/** Decodes nothing and records the domain of every still decode and every retirement, in order. */
private class PosterDomainRecorder : MediaDecodeTransport {
    val decoded = CopyOnWriteArrayList<MediaTrustDomain>()
    val retired = CopyOnWriteArrayList<MediaTrustDomain>()

    /** Records the domain the decode declares and returns no pixels. */
    override fun decode(
        bytes: ByteArray,
        edge: Int,
        oriented: Boolean,
        operation: Int,
    ): android.graphics.Bitmap? {
        decoded += MediaTrustScope.current()
        return null
    }

    /** No inspection: the poster path only decodes. */
    override fun inspect(bytes: ByteArray): ImageInspection? = null

    /** Records [domain] in call order. */
    override fun retireDomain(domain: MediaTrustDomain) {
        retired += domain
    }
}

/** Allocates a test-only opaque native draft token without loading the device ABI. */
private fun mediaReplyRevisionStub(): MessageDraftRevisionFfi {
    val unsafeClass = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafeClass
        .getMethod("allocateInstance", Class::class.java)
        .invoke(unsafe, MessageDraftRevisionFfi::class.java)
        as MessageDraftRevisionFfi
}

/** Exercises the default production path: no injected uploader or publisher test seam. */
@Suppress("LongMethod") // The native proxy and both cancellation/admission outcomes share one fixture.
private fun assertDraftlessMediaUsesTokenBoundNativeAdmission(
    mediaType: String,
    fileName: String,
    cancelBeforeUpload: Boolean = false,
    replyTarget: String? = null,
) = runTest {
    val calls = mutableListOf<String>()
    var uploadedRequest: MediaUploadRequestFfi? = null
    lateinit var controller: ConversationController
    val reference = mediaReference().copy(fileName = fileName, mediaType = mediaType)
    val marmot =
        mediaAdmissionBoundary(replyTarget, reference, calls) { request ->
            uploadedRequest = request
            if (replyTarget != null) {
                controller.replyingTo =
                    controller.timeline
                        .single()
                        .record
                        .copy(messageIdHex = "newer-poll")
            }
        }
    val appState =
        mediaSendReconciliationAppState().also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("test", marmot))
        }
    controller =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
            markdownParser = { emptyMarkdownDocument() },
        )

    controller.retryMembers()
    assertEquals(true, controller.canSendMessages)
    val seeded =
        requireNotNull(
            controller.queueAttachments(
                listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), mediaType, fileName)),
                caption = null,
                replyTarget = replyTarget,
            ),
        )
    val pending = controller.timeline.single().record
    assertEquals(replyTarget, MessageProjector.replyTargetMessageId(pending))

    if (cancelBeforeUpload) {
        assertTrue(controller.deleteMessage(pending, presentFailure = false))
        controller.uploadQueued(seeded)
        assertEquals(0, calls.count { it == "uploadMediaWithClientToken" })
        assertEquals(emptyList<TimelineMessage>(), controller.timeline)
        return@runTest
    }

    controller.uploadQueued(seeded)

    assertEquals(1, calls.count { it == "uploadMediaWithClientToken" })
    assertFalse(calls.contains("sendMediaAttachments"))
    assertEquals(replyTarget != null, calls.contains("sendMessageDraftWithClientToken"))
    assertEquals(replyTarget == null, calls.contains("sendPreparedMediaWithClientToken"))
    assertEquals("the upload itself never admits", false, uploadedRequest?.send)
    assertEquals(replyTarget, MessageProjector.replyTargetMessageId(controller.timeline.single().record))
    if (replyTarget != null) assertEquals("newer-poll", controller.replyingTo?.messageIdHex)
    assertEquals(mediaType, uploadedRequest?.attachments?.single()?.mediaType)
    assertEquals(MessageStatus.Pending, controller.timeline.single().status)
    assertFalse(controller.deleteMessage(pending, presentFailure = false))
}

/** Scripts native draft staging and token admission separately from the controller assertions. */
private fun mediaAdmissionBoundary(
    replyTarget: String?,
    reference: MediaAttachmentReferenceFfi,
    calls: MutableList<String>,
    onUpload: (MediaUploadRequestFfi) -> Unit,
): MarmotInterface {
    var stagedTarget: String? = null
    val draftRevision = mediaReplyRevisionStub()
    return Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        val name = method.name.substringBefore('-')
        calls += name
        when (name) {
            "toString" -> "draftless-media-boundary"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "localSendStatus" -> null
            "selectedMessageDraft" ->
                if (replyTarget == null) null else SelectedMessageDraftFfi(draftRevision, null)
            "saveMessageDraftIfRevision" -> {
                stagedTarget = args!![3] as String
                SelectedMessageDraftFfi(draftRevision, null)
            }
            "sendMessageDraftWithClientToken" -> {
                assertTrue(args!![1] === draftRevision)
                assertEquals(replyTarget, stagedTarget)
                LocalSendAcceptanceFfi(args[3] as String, CONFIRMED_MESSAGE_ID)
            }
            "uploadMediaWithClientToken" -> {
                val request = args!![2] as MediaUploadRequestFfi
                val token = args[3] as String
                onUpload(request)
                MediaUploadSubmissionFfi(
                    upload = MediaUploadResultFfi(listOf(MediaUploadAttachmentResultFfi(reference, 4uL)), null),
                    acceptance = if (request.send) LocalSendAcceptanceFfi(token, CONFIRMED_MESSAGE_ID) else null,
                )
            }
            "sendPreparedMediaWithClientToken" -> {
                assertEquals("a draft-less send consumes no draft", null, args!![5])
                LocalSendAcceptanceFfi(args[4] as String, CONFIRMED_MESSAGE_ID)
            }
            else -> error("Unexpected Marmot call: $name")
        }
    } as MarmotInterface
}

/** Exercises the voice reply hand-off through the shipping media sender and reviewed recording owner together. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationVoiceReplyRetryTest {
    /**
     * A voice reply leaves the review the moment its row is seeded. After a failed upload the failed bubble is the
     * only owner of the take, so the user cannot send it twice, and Retry uploads again and publishes once.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun voiceReplyHandsOffAtSeedAndTheFailedBubbleOwnsRetry() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val calls = mutableListOf<String>()
            val target = "e1".repeat(32)
            val reference = mediaReference().copy(fileName = "voice-1000ms.m4a", mediaType = "audio/mp4")
            var uploads = 0
            val engine =
                mediaAdmissionBoundary(target, reference, calls) {
                    uploads++
                    if (uploads == 1) error("controlled upload failure")
                }
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime("test", engine))
            val controller = voiceRetryController(state)
            val sender = ConversationMediaSender(state, controller, ApplicationProvider.getApplicationContext()) {}
            val handedOff = CompletableDeferred<Boolean>()
            val review = voiceRetryReview(this, sender, handedOff)
            val recording =
                java.io.File
                    .createTempFile("voice-reply", ".m4a")
                    .apply { writeBytes(byteArrayOf(1, 2, 3)) }
            try {
                controller.retryMembers()
                assertTrue("The fixture must admit media before testing upload Retry", controller.canSendMessages)
                controller.replyingTo =
                    TimelineProjector
                        .toAppMessageRecord(projectedMediaMessage(1uL, reference))
                        .copy(messageIdHex = target)
                review.offer(recording, 1_000L)
                val clip = checkNotNull(review.clip)
                assertTrue(review.send(clip))
                assertTrue("The seeded row must take the reply over", handedOff.await())
                assertNull(review.clip)
                assertFalse(recording.exists())
                assertFalse(review.send(clip))

                state.mutationsScope.coroutineContext.job.children
                    .toList()
                    .forEach { it.join() }
                assertEquals("Expected one failed upload, native calls: $calls", 1, uploads)
                assertTrue(
                    "The reply must be staged before upload failure",
                    calls.contains("saveMessageDraftIfRevision"),
                )
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                controller.retryFailedSend(failed)
                assertEquals(2, uploads)
                assertEquals(1, calls.count { it == "sendMessageDraftWithClientToken" })
            } finally {
                review.release()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}

/** Supplies authoritative send permission and a non-blocking Markdown fixture for the real voice sender. */
private fun voiceRetryController(state: WhiteNoiseAppState) =
    ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        markdownParser = { emptyMarkdownDocument() },
    )

/** Reports the sender's hand-off only after the real review owner has settled it. */
private fun voiceRetryReview(
    scope: CoroutineScope,
    sender: ConversationMediaSender,
    handedOff: CompletableDeferred<Boolean>,
) = VoiceRecordingReview(
    scope = scope,
    ownerIsCurrent = { true },
    send = { file, duration, guard, complete ->
        sender.sendVoiceAttachment(file, duration, guard) { accepted ->
            complete(accepted)
            handedOff.complete(accepted)
        }
    },
)

/** Large picks staged to private files go through MDK's file upload with the composer's send semantics. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationFileBackedMediaSendTest {
    /** A mixed album is sent from paths; temporary snapshots and the pick's own file are both gone afterwards. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mixedAlbumUploadsFromPathsAndDeletesEverySnapshotAfterAcceptance() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val requests = mutableListOf<MediaFileUploadRequestFfi>()
            val controller =
                fileBackedController(state) { request, _ ->
                    requests += request
                    assertTrue(request.attachments.all { java.io.File(it.sourcePath).isFile })
                    twoAttachmentUpload()
                }
            try {
                controller.retryMembers()
                val cover = PendingAttachment(VIDEO_BYTES, "image/jpeg", "cover.jpg")
                controller.sendAttachments(listOf(cover, video), "trip")

                val request = requests.single()
                assertFalse(request.send)
                assertEquals("trip", request.caption)
                assertEquals(listOf("cover.jpg", "clip.mp4"), request.attachments.map { it.fileName })
                val expectedSizes = listOf(VIDEO_BYTES.size.toULong(), STAGED_VIDEO_BYTES.toULong())
                assertEquals(expectedSizes, request.attachments.map { it.expectedSize })
                assertEquals(videoFile.absolutePath, request.attachments[1].sourcePath)
                val coverSnapshot = java.io.File(request.attachments[0].sourcePath)
                assertFalse("the in-memory item's temporary snapshot is call-scoped", coverSnapshot.exists())
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                assertNull(
                    "a file-backed item must not seed the host cache with an empty array",
                    state.cachedMediaPlaintext(mediaCacheKey(ACCOUNT_REF, GROUP_ID, CONFIRMED_MESSAGE_ID, 1)),
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A failed transfer keeps the pick's private snapshot, and Retry uploads the very same file. The failed
     * attempt's bytes are forgotten, and a Retry starts its own count rather than resuming a stale one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedTransferKeepsItsSnapshotAndRetryReusesTheSamePath() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val paths = mutableListOf<String>()
            val progressAtAttemptStart = mutableListOf<FileUploadProgress?>()
            lateinit var controller: ConversationController
            val retained = {
                checkNotNull(state.retainedMediaUploads(ACCOUNT_REF, GROUP_ID).get(controller.timeline.single().id))
            }
            controller =
                fileBackedController(state) { request, _ ->
                    paths += request.attachments.single().sourcePath
                    progressAtAttemptStart += retained().uploadProgress.value
                    retained().reportTransferProgress(STAGED_VIDEO_BYTES)
                    if (paths.size == 1) error("endpoint unavailable") else oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)

                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                assertTrue("a failed send keeps its snapshot for Retry", videoFile.exists())
                val failedProgress = controller.pendingUploadProgress(failed.record.messageIdHex)?.value
                assertNull("a failed send shows no bytes", failedProgress)
                retained().reportTransferProgress(3 * (STAGED_VIDEO_BYTES + 16L))

                controller.retryFailedSend(failed)

                assertEquals("each attempt starts without bytes", listOf(null, null), progressAtAttemptStart)
                assertEquals(listOf(videoFile.absolutePath, videoFile.absolutePath), paths)
                assertEquals(
                    CONFIRMED_MESSAGE_ID,
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Runs one file-backed send until its transfer is running, then cancels it through the bubble's delete: Cancel
     * stops the transfer before admission, settles the row as cancelled and deletes the pick.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelStopsARunningTransferBeforeAdmission() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val transferRunning = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var published = false
            val transfer: suspend (((() -> Unit)?) -> Unit) -> MediaUploadResultFfi = { register ->
                register { stopped.complete(Unit) }
                transferRunning.complete(Unit)
                stopped.await()
                register(null)
                error("media transfer cancelled")
            }
            val controller =
                fileBackedController(state, publish = { published = true }) { _, register -> transfer(register) }
            try {
                controller.retryMembers()
                val send = launch { controller.sendAttachments(listOf(video), null) }
                transferRunning.await()
                val pending = controller.timeline.single()
                assertEquals(MessageStatus.Pending, pending.status)

                assertTrue(controller.deleteMessageResult(pending.record, presentFailure = false).isSuccess)
                send.join()

                assertTrue(stopped.isCompleted)
                assertFalse(published)
                assertTrue("a cancelled send leaves no row, failed or pending", controller.timeline.isEmpty())
                assertNull("a cancelled send is not reported as a failure", state.toast)
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A reply keeps every attachment in memory; a file-backed item is refused before any row exists. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun replyRefusesAFileBackedItemWhileAnOrdinarySendQueuesIt() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val controller = fileBackedController(state) { _, _ -> error("nothing is uploaded") }
            try {
                controller.retryMembers()
                assertNull(
                    controller.queueAttachments(
                        listOf(video),
                        caption = null,
                        replyTarget = "e1".repeat(32),
                        replyVersion = controller.replySelectionVersion,
                    ),
                )
                assertTrue(controller.timeline.isEmpty())
                assertEquals(
                    "the refusal names the size, not a draft conflict",
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.media_file_too_large),
                    state.toast?.title,
                )
                assertTrue("a refused pick stays with its caller", checkNotNull(video.sourceFile).file.exists())

                assertTrue(controller.queueAttachments(listOf(video), caption = null, replyTarget = null) != null)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Once the upload has its references, the snapshot goes even while MDK still owns the unpublished send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun uploadedSnapshotIsReleasedWhileTheSendIsStillPending() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val controller =
                fileBackedController(state, publishSummary = { acceptedPendingSummary() }) { _, _ ->
                    oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)

                assertEquals(
                    "the accepted-pending send keeps its retained entry",
                    1,
                    state.retainedMediaUploads(ACCOUNT_REF, GROUP_ID).size(),
                )
                awaitDeleted(videoFile)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** In-memory sends that overflow the retained heap never release a failed file-backed send or a queued send. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedFileBackedSendSurvivesHeapPressureAndRetriesFromItsSnapshot() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val paths = mutableListOf<String>()
            val controller =
                fileBackedController(state) { request, _ ->
                    paths += request.attachments.single().sourcePath
                    if (paths.size == 1) error("endpoint unavailable") else oneAttachmentUpload()
                }
            try {
                controller.retryMembers()
                controller.sendAttachments(listOf(video), null)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)

                val first = controller.queueAttachments(listOf(inMemoryDocument("first.pdf")), caption = null)
                controller.queueAttachments(listOf(inMemoryDocument("second.pdf")), caption = null)

                assertTrue(controller.pendingAttachmentsList(failed.record.messageIdHex).isNotEmpty())
                assertTrue(videoFile.exists())
                assertTrue(
                    "a queued send keeps its bytes for its own upload",
                    controller.pendingAttachmentsList(checkNotNull(first).tempId).single().inMemoryBytes != null,
                )
                controller.retryFailedSend(failed)
                assertEquals(listOf(videoFile.absolutePath, videoFile.absolutePath), paths)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * Cancel pressed while the send waits behind another upload for the commit lock is kept, so the send
     * never transfers once it gets the lock and nothing is published.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelWhileWaitingBehindAnotherUploadStopsItBeforeAnyTransfer() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val video = stagedVideo(state)
            val videoFile = checkNotNull(video.sourceFile).file
            val waitingForLock = CompletableDeferred<Unit>()
            var transfers = 0
            var published = false
            val controller =
                fileBackedController(state, publish = { published = true }) { _, register ->
                    waitingForLock.complete(Unit)
                    state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) {
                        var stopped = false
                        register { stopped = true }
                        register(null)
                        if (stopped) error("media transfer cancelled")
                        transfers += 1
                        oneAttachmentUpload()
                    }
                }
            val otherUploadDone = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                val otherUpload =
                    launch {
                        state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { otherUploadDone.await() }
                    }
                runCurrent()
                val send = launch { controller.sendAttachments(listOf(video), null) }
                waitingForLock.await()
                val pending = controller.timeline.single()
                val cancel = async { controller.deleteMessageResult(pending.record, presentFailure = false) }
                runCurrent()

                otherUploadDone.complete(Unit)
                otherUpload.join()
                send.join()

                assertTrue(cancel.await().isSuccess)
                assertEquals(0, transfers)
                assertFalse(published)
                assertTrue(controller.timeline.isEmpty())
                assertNull(state.toast)
                awaitDeleted(videoFile)
            } finally {
                otherUploadDone.complete(Unit)
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** A large document picked in the composer is staged privately, sent from its path and deleted once sent. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerSendStagesALargeDocumentAndDeletesItOnceSent() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uri = scriptedDocument(state)
            val uploaded = CompletableDeferred<String>()
            val controller =
                fileBackedController(state) { request, _ ->
                    val path = request.attachments.single().sourcePath
                    assertTrue(java.io.File(path).isFile)
                    uploaded.complete(path)
                    oneAttachmentUpload()
                }
            val sender = composerSender(state, controller)
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(imageSlots = emptyList(), documentUris = listOf(uri), caption = "")

                val staged = java.io.File(uploaded.await())
                assertEquals(
                    uploadSourcesDirectory(state.appContext.cacheDir).canonicalFile,
                    staged.parentFile?.canonicalFile,
                )
                awaitDeleted(staged) { testScheduler.advanceUntilIdle() }
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A draft photo picked with a large video no longer shares the video's album: the collection plan sends the
     * video alone first (#2576), so the album never spends its ciphertext bound and nothing is left out.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aDraftPhotoPickedWithALargeVideoSendsInItsOwnMessage() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", ALBUM_VIDEO_BYTES)
            val photo = scriptedPick(state, "photo.jpg", "image/jpeg", DRAFT_PHOTO_BYTES.toLong())
            val uploaded = ChunkUploads()
            // The prepared draft photo goes up from memory once the video has been sent.
            val controller =
                fileBackedController(state, inMemoryUpload = { acceptedUploadResult(1) }) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            val albumLimits =
                FileBackedSendLimits(
                    perFileBytes = ALBUM_VIDEO_BYTES,
                    batchCiphertextBytes = ALBUM_VIDEO_BYTES + ALBUM_TAG_AND_SLACK_BYTES,
                )
            val sender =
                ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = { albumLimits }) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video), PendingMediaSlot("photo", photo)),
                    documentUris = emptyList(),
                    caption = "",
                    preparedImageAttachments = mapOf("photo" to draftPhoto()),
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                val photoState = awaitPhotoQueuedOrSettled(state)
                assertTrue("the photo is not left out", photoState != CollectionItemState.SKIPPED)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A draft photo after a large video is its own chunk now (#2576), prepared only after the video's upload has
     * released its staged copy, so it no longer competes with the video for disk and the video sends first
     * without a storage notice.
     */
    @Test
    fun aDraftPhotoWhoseCopiesDoNotFitBesideALargeVideoSendsAfterIt() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", ALBUM_VIDEO_BYTES)
            val photo = scriptedPick(state, "photo.jpg", "image/jpeg", DRAFT_PHOTO_BYTES.toLong())
            val uploaded = ChunkUploads()
            // The prepared draft photo goes up from memory once the video has been sent.
            val controller =
                fileBackedController(state, inMemoryUpload = { acceptedUploadResult(1) }) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            val roomyLimits =
                FileBackedSendLimits(perFileBytes = ALBUM_VIDEO_BYTES, batchCiphertextBytes = 4 * ALBUM_VIDEO_BYTES)
            // The video's two copies fit with less to spare than the photo's two copies need.
            val initialFree = SEND_RESERVE_BYTES + 2 * ALBUM_VIDEO_BYTES + DRAFT_PHOTO_BYTES
            val stagingDirectory = uploadSourcesDirectory(state.appContext.cacheDir)
            val alreadyStaged = stagedBytes(stagingDirectory)
            val usableSpace: (java.io.File) -> Long = { initialFree - (stagedBytes(stagingDirectory) - alreadyStaged) }
            val sender =
                ConversationMediaSender(
                    state,
                    controller,
                    state.appContext,
                    fileBackedLimits = { roomyLimits },
                    usableSpace = usableSpace,
                ) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video), PendingMediaSlot("photo", photo)),
                    documentUris = emptyList(),
                    caption = "",
                    preparedImageAttachments = mapOf("photo" to draftPhoto()),
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                val photoState = awaitPhotoQueuedOrSettled(state)
                assertTrue("the photo is not left out", photoState != CollectionItemState.SKIPPED)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * The album and a large document picked together are separate chunks of one collection (#2576). The
     * document is staged only after the album's upload, so the album sends first and no storage notice is
     * raised for a copy the album no longer holds.
     */
    @Test
    fun aLargeDocumentSendsAfterTheVideoWithoutAStorageNotice() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val document = scriptedDocument(state)
            val video = scriptedPick(state, "clip.mp4", "video/mp4", LARGER_VIDEO_BYTES)
            val uploaded = ChunkUploads()
            val controller =
                fileBackedController(state) { request, _ ->
                    uploaded.record(request.attachments.map { it.fileName })
                    oneAttachmentUpload()
                }
            // After the video lands there is room for the document's two copies alone, but not for its
            // snapshot beside the video's larger upload: 40 + 48 MiB are needed and 1 byte less is free.
            val initialFree = SEND_RESERVE_BYTES + 2 * LARGER_VIDEO_BYTES + SCRIPTED_DECLARED_BYTES - 1L
            val stagingDirectory = uploadSourcesDirectory(state.appContext.cacheDir)
            val alreadyStaged = stagedBytes(stagingDirectory)
            val usableSpace: (java.io.File) -> Long = { initialFree - (stagedBytes(stagingDirectory) - alreadyStaged) }
            val sender =
                ConversationMediaSender(
                    state,
                    controller,
                    state.appContext,
                    fileBackedLimits = ::senderLimits,
                    usableSpace = usableSpace,
                ) {}
            try {
                controller.retryMembers()
                sender.sendStagedAttachments(
                    imageSlots = listOf(PendingMediaSlot("video", video)),
                    documentUris = listOf(document),
                    caption = "",
                )

                val videoName = uploaded.first.await().single()
                assertTrue(videoName.matches(Regex("capture_\\d+\\.mp4")))
                assertEquals(1, uploaded.second.await().size)
                assertNull("no pick is refused or left out", state.toast)
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Bytes of every snapshot currently written under [directory]. */
    private fun stagedBytes(directory: java.io.File): Long = directory.walk().filter { it.isFile }.sumOf { it.length() }

    /** A photo the composer already prepared and kept in memory for its native draft. */
    private fun draftPhoto(): PendingAttachment {
        val bytes = ByteArray(DRAFT_PHOTO_BYTES) { 1 }
        return PendingAttachment(bytes, "image/jpeg", "photo.jpg")
    }

    /**
     * Publishes one sparse provider file of [size] bytes under [name] and returns its content Uri. A video starts
     * with a minimal movie header, so the metadata scrubber accepts it and its media data is the sparse rest.
     */
    private fun scriptedPick(
        state: WhiteNoiseAppState,
        name: String,
        mediaType: String,
        size: Long,
    ): android.net.Uri {
        val file = java.io.File(state.appContext.cacheDir, "sender-$name-${System.nanoTime()}")
        java.io.RandomAccessFile(file, "rw").use { output ->
            if (mediaType.startsWith("video/")) output.write(minimalMp4Header(size))
            output.setLength(size)
        }
        ScriptedPickProvider.picks[name] = ScriptedPick(file, mediaType, size)
        return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/$name")
    }

    /** A reply keeps picks in memory, so a large document is refused with the size notice, not a draft conflict. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerReplyRefusesALargeDocumentWithTheSizeNotice() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val uri = scriptedDocument(state)
            val controller = fileBackedController(state) { _, _ -> error("nothing is uploaded") }
            val sender = composerSender(state, controller)
            val rejected = CompletableDeferred<Unit>()
            try {
                controller.retryMembers()
                controller.replyingTo =
                    TimelineProjector
                        .toAppMessageRecord(projectedMediaMessage(1uL, mediaReference()))
                        .copy(messageIdHex = "e1".repeat(32))
                sender.sendStagedAttachments(
                    imageSlots = emptyList(),
                    documentUris = listOf(uri),
                    caption = "",
                    onRejected = { rejected.complete(Unit) },
                )

                rejected.await()
                assertEquals(
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.media_file_too_large),
                    state.toast?.title,
                )
                assertTrue(controller.timeline.isEmpty())
                assertTrue(uploadSourcesDirectory(state.appContext.cacheDir).list().orEmpty().isEmpty())
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Two documents picked together that cannot share the in-memory budget are both sent, not just the first. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerSendsTwoLargeDocumentsPickedTogether() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
            val picks =
                listOf("first.bin", "second.bin").map {
                    scriptedPick(state, it, "application/octet-stream", IN_MEMORY_DOCUMENT_BYTES.toLong())
                }
            val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
            val bothSent = CompletableDeferred<Unit>()
            val controller = recordingUploadController(state, sent, bothSent)
            try {
                controller.retryMembers()
                composerSender(state, controller).sendStagedAttachments(emptyList(), picks, caption = "")

                bothSent.await()
                assertEquals(listOf("first.bin", "second.bin"), sent.sorted())
                assertTrue(controller.timeline.none { it.status == MessageStatus.Failed })
            } finally {
                ScriptedPickProvider.picks.clear()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }
}

/** A 20 MiB in-memory document; two of them overflow the 32 MiB retained heap. */
private fun inMemoryDocument(name: String): PendingAttachment {
    val bytes = ByteArray(IN_MEMORY_DOCUMENT_BYTES)
    return PendingAttachment(bytes, "application/pdf", name)
}

/** A controller whose in-memory and file uploads both record the names they send, completing [done] at two. */
private fun recordingUploadController(
    state: WhiteNoiseAppState,
    sent: MutableList<String>,
    done: CompletableDeferred<Unit>,
): ConversationController {
    val record = { names: List<String> ->
        sent += names
        if (sent.size >= 2) done.complete(Unit)
    }
    return ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaUploader = { _, _, request ->
            record(request.attachments.map { it.fileName })
            uploadResult(mediaReference())
        },
        mediaFileUploader = { _, _, request, _ ->
            record(request.attachments.map { it.fileName })
            oneAttachmentUpload()
        },
        fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        mediaPublisher = { _, _, _, _ -> acceptedPendingSummary() },
        markdownParser = { emptyMarkdownDocument() },
    )
}

/** The composer's media sender with native limits supplied, so no MarmotKit library is loaded. */
private fun composerSender(
    state: WhiteNoiseAppState,
    controller: ConversationController,
) = ConversationMediaSender(state, controller, state.appContext, fileBackedLimits = ::senderLimits) {}

/** Native limits for the composer's reader, without loading MarmotKit. */
private fun senderLimits() = FileBackedSendLimits(FILE_BACKED_ATTACHMENT_MAX_BYTES, FILE_BATCH_CIPHERTEXT_BYTES)

/** Publishes a 4 KiB document whose provider declares 40 MiB, larger than the in-memory cap. */
private fun scriptedDocument(state: WhiteNoiseAppState): android.net.Uri {
    Robolectric.setupContentProvider(ScriptedPickProvider::class.java, SENDER_PICKS_AUTHORITY)
    val file =
        java.io.File(state.appContext.cacheDir, "sender-pick-${System.nanoTime()}.pdf").apply {
            writeBytes(ByteArray(SCRIPTED_DOCUMENT_BYTES) { 3 })
        }
    ScriptedPickProvider.picks["report.pdf"] = ScriptedPick(file, "application/pdf", SCRIPTED_DECLARED_BYTES)
    return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/report.pdf")
}

/**
 * A controller whose file uploads run [upload] with the cancel registration the native control would
 * receive. The in-memory uploader runs [inMemoryUpload], which by default must never be reached, and every
 * publish reports relay acceptance.
 */
private fun fileBackedController(
    state: WhiteNoiseAppState,
    publish: () -> Unit = {},
    publishSummary: () -> SendSummaryFfi = { requireNotNull(uploadResult(mediaReference()).sent) },
    inMemoryUpload: (MediaUploadRequestFfi) -> MediaUploadResultFfi = {
        error("the in-memory upload path must not run")
    },
    upload: suspend (MediaFileUploadRequestFfi, ((() -> Unit)?) -> Unit) -> MediaUploadResultFfi,
) = ConversationController(
    appState = state,
    initialGroup = group(),
    initialMemberSnapshot = memberSnapshot(),
    groupRosterReader = { _, _ -> authoritativeRoster() },
    mediaUploader = { _, _, request -> inMemoryUpload(request) },
    mediaFileUploader = { _, _, request, register -> upload(request, register) },
    fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
    mediaPublisher = { _, _, _, _ ->
        publish()
        publishSummary()
    },
    markdownParser = { emptyMarkdownDocument() },
)

/**
 * A controller whose native uploads go to [inMemory] or [fromFiles], so a test in another package can inspect the
 * exact bytes and files a send hands to MDK. Each upload result is accepted and publication succeeds as in
 * [fileBackedController].
 */
internal fun uploadCapturingController(
    state: WhiteNoiseAppState,
    inMemory: suspend (MediaUploadRequestFfi) -> MediaUploadResultFfi,
    fromFiles: suspend (MediaFileUploadRequestFfi) -> MediaUploadResultFfi,
) = ConversationController(
    appState = state,
    initialGroup = group(),
    initialMemberSnapshot = memberSnapshot(),
    groupRosterReader = { _, _ -> authoritativeRoster() },
    mediaUploader = { _, _, request -> inMemory(request) },
    mediaFileUploader = { _, _, request, _ -> fromFiles(request) },
    fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
    mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
    mediaPublisher = { _, _, _, _ -> requireNotNull(uploadResult(mediaReference()).sent) },
    markdownParser = { emptyMarkdownDocument() },
)

/** An accepted, not yet published upload result for [count] attachments. */
internal fun acceptedUploadResult(count: Int) =
    MediaUploadResultFfi(
        attachments = List(count) { MediaUploadAttachmentResultFfi(mediaReference(), 4uL) },
        sent = null,
    )

/** A video pick already staged to a private snapshot under the app's upload directory. */
private fun stagedVideo(state: WhiteNoiseAppState): PendingAttachment {
    val directory = uploadSourcesDirectory(state.appContext.cacheDir)
    val read =
        dev.ipf.whitenoise.android.ui.conversation.media.readStagedDocument(directory, STAGED_VIDEO_BYTES) {
            java.io.ByteArrayInputStream(ByteArray(STAGED_VIDEO_BYTES.toInt()))
        }
    val source = (read as dev.ipf.whitenoise.android.ui.conversation.media.StagedDocumentRead.Success).source
    return PendingAttachment(ByteArray(0), VIDEO_MEDIA_TYPE, "clip.mp4", "1280x720", sourceFile = source)
}

/** One accepted upload result per attachment of a two-item album. */
private fun twoAttachmentUpload() =
    MediaUploadResultFfi(
        attachments =
            listOf(
                MediaUploadAttachmentResultFfi(mediaReference(), 4uL),
                MediaUploadAttachmentResultFfi(videoReference(), 4uL),
            ),
        sent = null,
    )

/** The accepted reference of the staged video. */
private fun videoReference() = mediaReference().copy(fileName = "clip.mp4", mediaType = VIDEO_MEDIA_TYPE)

/** One accepted upload result for a single file-backed item. */
private fun oneAttachmentUpload() =
    MediaUploadResultFfi(
        attachments = listOf(MediaUploadAttachmentResultFfi(mediaReference().copy(fileName = "clip.mp4"), 4uL)),
        sent = null,
    )

/** Waits for the off-Main deletion that follows a retained upload's release, running [drive] between checks. */
private fun awaitDeleted(
    file: java.io.File,
    drive: () -> Unit = {},
) {
    repeat(DELETE_POLL_ATTEMPTS) {
        drive()
        shadowOf(Looper.getMainLooper()).idle()
        if (!file.exists()) return
        Thread.sleep(DELETE_POLL_INTERVAL_MS)
    }
    throw AssertionError("the private snapshot was not deleted")
}

private const val STAGED_VIDEO_BYTES = 2L * 1024L * 1024L
private const val IN_MEMORY_DOCUMENT_BYTES = 20 * 1024 * 1024
private const val SCRIPTED_DOCUMENT_BYTES = 4096
private const val SCRIPTED_DECLARED_BYTES = 40L * 1024L * 1024L
private const val SENDER_PICKS_AUTHORITY = "dev.ipf.whitenoise.test.senderpicks"
private const val ALBUM_VIDEO_BYTES = 33L * 1024L * 1024L
private const val ALBUM_TAG_AND_SLACK_BYTES = 116L
private const val DRAFT_PHOTO_BYTES = 200

// A sparse video whose upload writes more than a 40 MiB document's.
private const val LARGER_VIDEO_BYTES = 48L * 1024L * 1024L

// The free space every file-backed staging check leaves to the rest of the app.
private const val SEND_RESERVE_BYTES = 64L * 1024L * 1024L
private const val FILE_BATCH_CIPHERTEXT_BYTES = 900L * 1024L * 1024L
private const val DELETE_POLL_ATTEMPTS = 200
private const val DELETE_POLL_INTERVAL_MS = 10L

/**
 * A controller for collection-operation tests: each in-memory upload runs [upload] and returns one reference
 * per attachment, and each publish runs [publish] with its caption and is accepted pending under its own
 * canonical id, so several chunks never share a bridge. [disappearingSecs] sets the group's timer.
 */
internal fun collectionLifecycleController(
    state: WhiteNoiseAppState,
    disappearingSecs: ULong = 0uL,
    upload: suspend (MediaUploadRequestFfi) -> Unit = {},
    publish: suspend (String?) -> Unit = {},
): ConversationController {
    var published = 0
    return ConversationController(
        appState = state,
        initialGroup = group().copy(disappearingMessageSecs = disappearingSecs),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaUploader = { _, _, request ->
            upload(request)
            acceptedUploadResult(request.attachments.size)
        },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        mediaPublisher = { _, _, _, caption ->
            publish(caption)
            published += 1
            acceptedPendingSummary().copy(messageIds = listOf("%064x".format(published)))
        },
        markdownParser = { emptyMarkdownDocument() },
    )
}

/** The attachment names of the first two uploads, in order; later uploads are ignored. */
private class ChunkUploads {
    val first = CompletableDeferred<List<String>>()
    val second = CompletableDeferred<List<String>>()

    /** Completes [first], then [second], with one upload's attachment names. */
    fun record(names: List<String>) {
        if (!first.complete(names)) second.complete(names)
    }
}

/**
 * Waits until the collection's draft photo is uploading or sent, or its operation has finished (a skip would
 * also show a notice), and returns the photo's state, or null once the operation is gone.
 */
private suspend fun awaitPhotoQueuedOrSettled(state: WhiteNoiseAppState): CollectionItemState? {
    val reached = setOf(CollectionItemState.UPLOADING, CollectionItemState.PUBLISHED, CollectionItemState.SKIPPED)
    val operations =
        state.attachmentCollections.operations.first { all ->
            all.values.none { operation -> operation.items.any { it.id == "photo" && it.state !in reached } }
        }
    return operations.values
        .flatMap { it.items }
        .firstOrNull { it.id == "photo" }
        ?.state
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
     * Switching accounts while a voice note's bytes are on the network cancels the send, as the switch retires the
     * media session: the late upload is admitted for neither account (#4900).
     */
    @Test
    fun anAccountSwitchDuringTheUploadAdmitsNothing() =
        runTest {
            Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
            val fixture = parkedUploadFixture()
            try {
                val send = async { fixture.controller.uploadQueued(fixture.seeded) }
                val upload = fixture.parked.await()
                fixture.appState.switchMediaSessionForTest("bob")
                upload.finish()
                send.join()

                assertTrue("the switch cancels the send", send.isCancelled)
                assertFalse("nothing is admitted", "sendPreparedMediaWithClientToken" in fixture.calls)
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
                assertNull("a draft-less send consumes no draft", args!![5])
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
