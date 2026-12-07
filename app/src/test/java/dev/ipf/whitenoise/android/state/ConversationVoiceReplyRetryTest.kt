package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaAdmissionBoundary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.voiceRetryReview
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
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
