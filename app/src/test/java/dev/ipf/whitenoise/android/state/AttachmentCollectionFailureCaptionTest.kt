package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.ui.conversation.CollectionTokenStatus
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.ownedByComposerDraft
import dev.ipf.whitenoise.android.ui.conversation.resumeCollection
import dev.ipf.whitenoise.android.ui.conversation.retryFailedCollectionChunks
import dev.ipf.whitenoise.android.ui.conversation.withTokenStatuses
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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

    /** A Delete overtaking a delayed handover probe must not send an accepted caption twice. */
    @Test
    fun deletingWhileTheFirstProbeWaitsDoesNotHandOffAnAcceptedCaption() {
        val probes = AtomicInteger()
        val release = CountDownLatch(1)
        val native =
            nativeBoundary { method, _ ->
                check(method == "localSendStatus")
                if (probes.incrementAndGet() == 1) check(release.await(10, TimeUnit.SECONDS))
                LocalSendStatusFfi.Completed(pendingLocalSend(listOf("accepted")))
            }
        withRaceServer(native) { fixture ->
            fixture.server.onPublish = {
                if (fixture.server.publishes.size == 1) error("lost admission response")
            }
            fixture.send(fixture.filesOnDisk(2), CAPTION)
            try {
                awaitUntil("first probe started") { probes.get() == 1 }
                fixture.controller.discardFailedSend(requireNotNull(fixture.failedMessage(0)))
            } finally {
                release.countDown()
            }
            awaitUntil("second file delivered") { fixture.operation == null }
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
        }
    }

    /** Delete can pause a send that is still awaiting MDK. Resume must wait before probing and sending file two. */
    @Test
    fun resumeWaitsForTheCarrierProbeAfterDeletePausesTheSend() {
        val probes = AtomicInteger()
        val release = CountDownLatch(1)
        val native =
            nativeBoundary { method, _ ->
                check(method == "localSendStatus")
                if (probes.incrementAndGet() == 1) check(release.await(10, TimeUnit.SECONDS))
                error("status unavailable")
            }
        withRaceServer(native) { fixture ->
            fixture.server.onPublish = {
                if (fixture.server.publishes.size == 1) error("lost admission response")
            }
            fixture.send(fixture.filesOnDisk(2), CAPTION)
            val resumed = mutableListOf<String>()
            val original =
                try {
                    awaitUntil("handover probe started") { probes.get() == 1 }
                    val row = requireNotNull(fixture.failedMessage(0))
                    fixture.controller.discardFailedSend(row)
                    val paused = requireNotNull(fixture.operation)
                    assertTrue(paused.paused)
                    fixture.sender.resumeCollection(paused.id) { token ->
                        resumed += token
                        CollectionTokenStatus.ACCEPTED
                    }
                    testScheduler.runCurrent()
                    assertTrue(collectionResumeInProgress(paused.id))
                    assertTrue(resumed.isEmpty())
                    assertEquals(listOf("note-1.txt"), fixture.server.attempts)
                    row.record.messageIdHex
                } finally {
                    release.countDown()
                }
            awaitUntil("remaining file sent") { fixture.operation == null }
            settleSend()
            assertEquals(listOf(original), resumed)
            assertEquals(listOf("note-1.txt", "note-2.txt"), fixture.server.attempts)
            assertEquals(listOf(CAPTION, null), fixture.server.publishes)
        }
    }

    /** After a restart only a composer that still owns all the files can take back a rejected send. */
    @Test
    fun unansweredProbeKeepsTheOriginalTokenAndCaption() =
        lostPublish({ error("status unavailable") }) { fixture, original ->
            assertEquals(original, fixture.failedMessage(0))
            assertEquals(listOf(true, false), fixture.captionFlags())
            assertEquals(listOf(CAPTION), fixture.server.publishes)
            val paused = requireNotNull(fixture.operation)
            assertTrue(paused.paused)
            val restored = decodeCollectionOperation(encodeCollectionOperation(paused, withUris = true))
            val absent = mapOf(original.record.messageIdHex to CollectionTokenStatus.NOT_ACCEPTED)
            val rejected = restored.withTokenStatuses(absent, fixture.registry.now())
            assertTrue(rejected.chunks.all { it.clientToken == null })
            assertEquals(listOf(true, false), rejected.chunks.map { it.carriesCaption })
            // The fixture staged private copies without native draft IDs. Discarding them here loses the files.
            assertTrue(rejected.outlivesExpiry)
            assertFalse(rejected.ownedByComposerDraft)
            val saved =
                rejected.items.map { item ->
                    item.copy(storedDraft = CollectionStoredDraft(item.id, 6L, "text/plain"))
                }
            assertTrue(rejected.copy(items = saved).ownedByComposerDraft)
        }

    /** A refused Delete must not turn another publication failure after Resume into a successful Cancel. */
    @Test
    fun retryableAfterRefusedDeleteAndAnotherLostResponse() =
        lostPublish({ error("status unavailable") }) { fixture, original ->
            val paused = requireNotNull(fixture.operation)
            fixture.controller.discardFailedSend(original)
            val upload = requireNotNull(fixture.controller.retainedMediaUploads.get(original.id))
            assertTrue(!upload.isTransferCancelRequested)
            fixture.server.onPublish = { error("second admission response lost") }
            fixture.sender.resumeCollection(paused.id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("retry stopped") {
                fixture.server.publishes.size >= 2 && fixture.operation?.phase != CollectionOperationPhase.RUNNING
            }
            assertTrue(fixture.operation?.paused == true)
            assertEquals(original.id, fixture.failedMessage(0)?.id)
            assertEquals(listOf(CAPTION, CAPTION), fixture.server.publishes)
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
            awaitUntil("send completed or stopped") {
                fixture.operation?.phase != CollectionOperationPhase.RUNNING
            }
            assertEquals(original.record.messageIdHex, probed.get())
            verify(fixture, original)
        }
    }

    private companion object {
        const val CAPTION = "travel documents"
    }
}
