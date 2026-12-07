package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.PHOTO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.PHOTO_PICK
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.PosterDomainRecorder
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.VIDEO_MEDIA_TYPE
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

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
