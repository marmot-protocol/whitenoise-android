package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MediaUploadSubmissionFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReplyRevisionStub
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryReview
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Exercises voice and contact reply hand-off through the shipping media sender without touching composer drafts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationVoiceReplyRetryTest {
    /**
     * A voice reply leaves review at seed without touching the composer draft. After a failed upload, Retry uploads
     * again and admits directly to the original reply target under the same token even if composer reply state moves.
     */
    @Test
    fun voiceReplyHandsOffAtSeedAndTheFailedBubbleOwnsRetry() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val target = "e1".repeat(32)
            val reference = mediaReference().copy(fileName = "voice-1000ms.m4a", mediaType = "audio/mp4")
            val harness = DraftlessReplyBoundary(target, reference, failFirstUpload = true)
            installRuntime(state, harness.engine)
            val controller = voiceRetryController(state)
            val sender = ConversationMediaSender(state, controller, ApplicationProvider.getApplicationContext()) {}
            val handedOff = CompletableDeferred<Boolean>()
            val review = voiceRetryReview(this, sender, handedOff)
            val recording =
                java.io.File
                    .createTempFile("voice-reply", ".m4a")
                    .apply { writeBytes(minimalCleanM4aBytes()) }
            try {
                controller.retryMembers()
                assertTrue("The fixture must admit media before testing upload Retry", controller.canSendMessages)
                controller.replyingTo = replyRecord(target, reference)
                review.offer(recording, 1_000L)
                val clip = checkNotNull(review.clip)
                assertTrue(review.send(clip))
                assertTrue("The seeded row must take the reply over", handedOff.await())
                assertNull(review.clip)
                assertFalse(recording.exists())
                assertFalse(review.send(clip))
                joinMutations(state)
                assertEquals("Expected one failed upload, native calls: ${harness.calls}", 1, harness.uploads)
                assertTrue(
                    "Voice reply must never read or write a draft: ${harness.calls}",
                    harness.draftCalls().isEmpty(),
                )
                // Simulate the composer moving on to another reply target before Retry.
                controller.replyingTo = replyRecord("e2".repeat(32), reference)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                controller.retryFailedSend(failed)
                assertEquals(2, harness.uploads)
                assertEquals(1, harness.calls.count { it == "sendPreparedMediaReplyWithClientToken" })
                assertEquals(target, harness.admittedReplyTarget)
                assertNull(harness.admittedCaption)
                assertTrue("Retry must never touch a draft: ${harness.calls}", harness.draftCalls().isEmpty())
            } finally {
                review.release()
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A shared contact reply never touches the composer draft, preserves its vCard caption and original reply target
     * across upload failure and Retry, and admits via sendPreparedMediaReplyWithClientToken (#4902).
     */
    @Test
    fun contactReplyAdmitsAndRetriesWithoutTouchingComposerDraft() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val target = "c1".repeat(32)
            val reference = mediaReference().copy(fileName = "ada-lovelace.vcf", mediaType = "text/vcard")
            val harness = DraftlessReplyBoundary(target, reference, failFirstUpload = true)
            installRuntime(state, harness.engine)
            val controller = voiceRetryController(state)
            val sender = ConversationMediaSender(state, controller, ApplicationProvider.getApplicationContext()) {}
            try {
                controller.retryMembers()
                assertTrue(controller.canSendMessages)
                controller.replyingTo = replyRecord(target, reference)
                sender.sendSharedContact(SharedContact(name = "Ada Lovelace", phone = "+15550100", email = null))
                joinMutations(state)
                assertEquals(1, harness.uploads)
                assertTrue("Contact reply must never touch a draft: ${harness.calls}", harness.draftCalls().isEmpty())
                controller.replyingTo = null
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                controller.retryFailedSend(failed)
                assertEquals(2, harness.uploads)
                assertEquals(1, harness.calls.count { it == "sendPreparedMediaReplyWithClientToken" })
                assertEquals(target, harness.admittedReplyTarget)
                assertTrue(harness.admittedCaption.orEmpty().contains("Ada Lovelace"))
                assertTrue("Retry must never touch a draft: ${harness.calls}", harness.draftCalls().isEmpty())
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /**
     * A captured composer-shelf photo and file reply admits via sendPreparedMediaReplyWithClientToken passing its
     * captured draft revision as consumingDraft, so Retry still succeeds to the original target after a failed upload
     * unlocks the composer and the user moves to another reply or draft (#4902).
     */
    @Test
    fun capturedPhotoAndFileReplyRetriesAfterComposerDraftChanges() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = mediaSendReconciliationAppState()
            val target = "f1".repeat(32)
            val reference = mediaReference().copy(fileName = "photo.jpg", mediaType = "image/jpeg")
            val capturedRevision = mediaReplyRevisionStub()
            val harness =
                DraftlessReplyBoundary(
                    expectedTarget = target,
                    reference = reference,
                    failFirstUpload = true,
                    capturedRevision = capturedRevision,
                )
            installRuntime(state, harness.engine)
            val controller = voiceRetryController(state)
            val sender = ConversationMediaSender(state, controller, ApplicationProvider.getApplicationContext()) {}
            val photoUri = android.net.Uri.parse("content://test/photo.jpg")
            val docUri = android.net.Uri.parse("content://test/notes.txt")
            val slot = PendingMediaSlot(id = "slot-1", uri = photoUri)
            val preparedPhoto = PendingAttachment(byteArrayOf(1, 2, 3), "image/jpeg", "photo.jpg")
            val preparedDoc = PendingAttachment("hello".toByteArray(), "text/plain", "notes.txt")
            try {
                controller.retryMembers()
                assertTrue(controller.canSendMessages)
                controller.replyingTo = replyRecord(target, reference)
                sender.sendStagedAttachments(
                    imageSlots = listOf(slot),
                    documentUris = listOf(docUri),
                    caption = "see attached",
                    preparedImageAttachments = mapOf(slot.id to preparedPhoto),
                    preparedDocumentAttachments = mapOf(docUri to preparedDoc),
                )
                joinMutations(state)
                assertEquals(1, harness.uploads)
                val failed = controller.timeline.single()
                assertEquals(MessageStatus.Failed, failed.status)
                // Simulate the unlocked composer moving to another reply target before Retry.
                controller.replyingTo = replyRecord("f2".repeat(32), reference)
                controller.retryFailedSend(failed)
                assertEquals(2, harness.uploads)
                assertEquals(1, harness.calls.count { it == "sendPreparedMediaReplyWithClientToken" })
                assertFalse(harness.calls.contains("sendMessageDraftWithClientToken"))
                assertEquals(target, harness.admittedReplyTarget)
                assertEquals("see attached", harness.admittedCaption)
                assertTrue(harness.admittedConsumingDraft === capturedRevision)
            } finally {
                finishMediaFixture(controller, state)
                Dispatchers.resetMain()
            }
        }

    /** Installs a fake [MarmotInterface] on [state] for this test run. */
    private fun installRuntime(
        state: WhiteNoiseAppState,
        engine: MarmotInterface,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(state, AppMarmotRuntime("test", engine))
    }

    /** Joins every queued mutation job spawned by the media sender. */
    private suspend fun joinMutations(state: WhiteNoiseAppState) {
        state.mutationsScope.coroutineContext.job.children
            .toList()
            .forEach { it.join() }
    }

    /** Builds a projected message record usable as a reply target. */
    private fun replyRecord(
        target: String,
        reference: MediaAttachmentReferenceFfi,
    ) = TimelineProjector.toAppMessageRecord(projectedMediaMessage(1uL, reference)).copy(messageIdHex = target)

    /**
     * Native boundary that rejects any composer-draft read or write and records draftless prepared-reply admission.
     */
    private class DraftlessReplyBoundary(
        private val expectedTarget: String,
        private val reference: MediaAttachmentReferenceFfi,
        private val failFirstUpload: Boolean,
        private val capturedRevision: MessageDraftRevisionFfi? = null,
    ) {
        val calls = mutableListOf<String>()
        var uploads = 0
        var admittedReplyTarget: String? = null
        var admittedCaption: String? = null
        var admittedConsumingDraft: MessageDraftRevisionFfi? = null

        /** Returns any composer-draft call made against this boundary. */
        fun draftCalls(): List<String> = calls.filter { it.contains("Draft", ignoreCase = true) }

        val engine: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                val name = method.name.substringBefore('-')
                calls += name
                when (name) {
                    "toString" -> "draftless-reply-boundary"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "localSendStatus" -> null
                    "selectedMessageDraft" -> {
                        val rev = requireNotNull(capturedRevision) { "Draftless reply must not read drafts" }
                        SelectedMessageDraftFfi(rev, null)
                    }
                    "saveMessageDraftIfRevision" -> {
                        val rev = requireNotNull(capturedRevision) { "Draftless reply must not write drafts" }
                        SelectedMessageDraftFfi(rev, null)
                    }
                    "uploadMediaWithClientToken" -> {
                        val request = args!![2] as MediaUploadRequestFfi
                        uploads++
                        if (failFirstUpload && uploads == 1) error("controlled upload failure")
                        val uploaded =
                            request.attachments.map {
                                MediaUploadAttachmentResultFfi(
                                    reference.copy(fileName = it.fileName, mediaType = it.mediaType),
                                    4uL,
                                )
                            }
                        MediaUploadSubmissionFfi(
                            upload = MediaUploadResultFfi(uploaded, null),
                            acceptance = if (request.send) LocalSendAcceptanceFfi(args[3] as String, "sent") else null,
                        )
                    }
                    "sendPreparedMediaReplyWithClientToken" -> {
                        admittedReplyTarget = args!![2] as String
                        admittedCaption = args[4] as String?
                        admittedConsumingDraft = args[6] as MessageDraftRevisionFfi?
                        assertEquals(capturedRevision, admittedConsumingDraft)
                        assertEquals(expectedTarget, admittedReplyTarget)
                        LocalSendAcceptanceFfi(args[5] as String, "confirmed-reply")
                    }
                    else -> error("Unexpected Marmot call on draftless reply path: $name")
                }
            } as MarmotInterface
    }
}
