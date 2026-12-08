package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * A Retry from a viewer whose controller never loaded its timeline, as the media library's are, still lifts the
 * retried content's decode quarantine: the reference is found in MDK's attachment history instead (#4902).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LibraryRetryForgivenessTest {
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Uses the real app state and controller with only the native boundary replaced. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
    }

    /** Cancels fixture transfers and removes its private temporary cache. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** The retried image decodes again at once, and content the Retry did not name stays quarantined. */
    @Test
    fun aRetryFromAnUnloadedTimelineForgivesTheContent() {
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
            )
        val ledger = MediaRefusalLedger()
        val retried = "decode:512:0:" + reference(0).plaintextSha256
        val other = "decode:512:0:" + reference(1).plaintextSha256
        ledger.refuse(retried, Long.MAX_VALUE)
        ledger.refuse(other, Long.MAX_VALUE)
        try {
            assertTrue("the library controller has no loaded rows", controller.messageById.isEmpty())

            controller.retryAttachmentTransfer(request(0).messageIdHex, 0, onAccepted = {}, onFailure = {})

            val deadline = System.nanoTime() + Duration.ofSeconds(WAIT_SECONDS).toNanos()
            while (ledger.refused(retried, 0L) && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(STEP_MILLIS))
            }
            assertFalse("the retried content decodes again", ledger.refused(retried, 0L))
            assertTrue("other content stays quarantined", ledger.refused(other, 0L))
        } finally {
            controller.onCleared()
        }
    }

    private companion object {
        const val WAIT_SECONDS = 10L
        const val STEP_MILLIS = 10L
    }
}
