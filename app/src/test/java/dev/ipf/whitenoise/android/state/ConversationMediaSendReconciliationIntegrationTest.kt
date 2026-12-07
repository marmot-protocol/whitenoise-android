package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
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
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.pendingVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollCoordinator
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollMode
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollWriter
import dev.ipf.whitenoise.android.ui.conversation.revealSentAtLiveTail
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
