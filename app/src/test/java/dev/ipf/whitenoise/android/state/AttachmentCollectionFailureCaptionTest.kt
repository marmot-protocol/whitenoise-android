package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

/** A lost admission response leaves the original token authoritative even before a projection arrives. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentCollectionFailureCaptionTest {
    /** The first file was accepted. No projection arrives to rescue a second publication of its caption. */
    @Test
    fun delayedProjectionDoesNotMoveAnAcceptedCaption() =
        lostPublish({ LocalSendStatusFfi.Completed(pendingLocalSend(listOf("accepted"))) }) { fixture, original ->
            assertTrue(fixture.operation == null)
            assertTrue(original.id !in fixture.controller.optimisticMessages)
            fixture.controller.retryFailedSend(original)
            settleSend()
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
            assertEquals(2, fixture.server.attempts.size)
        }

    /** An unanswered probe keeps the caption with the retryable first row and lets file two go on without it. */
    @Test
    fun unansweredProbeKeepsTheOriginalTokenAndCaption() =
        lostPublish({ error("status unavailable") }) { fixture, original ->
            assertEquals(original, fixture.failedMessage(0))
            assertEquals(listOf(true, false), fixture.captionFlags())
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
        }

    /** A confirmed absence lets the second file carry the caption and the first retry without it. */
    @Test
    fun nonAcceptanceLetsTheNextFileTakeTheCaption() =
        lostPublish({ null }) { fixture, original ->
            assertTrue(original.id !in fixture.controller.optimisticMessages)
            assertEquals(listOf(CAPTION, CAPTION), fixture.server.publishes)
            fixture.controller.retryFailedCollectionChunks(requireNotNull(fixture.operation).id)
            awaitUntil("first file retried") { fixture.operation == null }
            assertEquals(listOf(CAPTION, CAPTION, null), fixture.server.publishes)
        }

    /** Capture the failed bubble before the runner advances so Retry can use the original row. */
    private fun lostPublish(
        status: () -> LocalSendStatusFfi?,
        verify: suspend TestScope.(RaceFixture, TimelineMessage) -> Unit,
    ) {
        val probed = AtomicReference<String>()
        val native =
            nativeBoundary { method, args ->
                when (method) {
                    "localSendStatus" -> {
                        probed.set(args[2] as String)
                        status()
                    }
                    else -> error("unexpected call: $method")
                }
            }
        withRaceServer(native) { fixture ->
            fixture.server.onPublish = {
                if (fixture.server.publishes.size == 1) error("lost admission response")
            }
            fixture.send(fixture.filesOnDisk(2), CAPTION)
            awaitWithinTheMoment("first failure") { fixture.failedMessage(0) != null }
            val original = requireNotNull(fixture.failedMessage(0))
            awaitUntil("second file sent") {
                fixture.operation == null || fixture.operation?.phase == CollectionOperationPhase.BLOCKED
            }
            assertEquals(original.record.messageIdHex, probed.get())
            verify(fixture, original)
        }
    }

    private companion object {
        const val CAPTION = "travel documents"
    }
}
