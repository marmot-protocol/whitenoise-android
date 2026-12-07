package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.applyProjection
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.attachedChatsController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.pendingVideo
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.uploadResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
