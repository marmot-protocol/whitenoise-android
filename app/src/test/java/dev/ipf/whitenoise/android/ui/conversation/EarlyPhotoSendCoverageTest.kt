package dev.ipf.whitenoise.android.ui.conversation

import android.net.Uri
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.CollectionOperationPhase
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_WORKERS_PER_AUTHORITY
import dev.ipf.whitenoise.android.ui.conversation.media.PendingMediaSlot
import dev.ipf.whitenoise.android.ui.conversation.media.runBoundedProviderRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Sends photos the composer has not prepared (#5944) through the shipping sender, with scripted native calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EarlyPhotoSendCoverageTest {
    private companion object {
        /** Four such photos fit one message as they were taken, about 17 MB, but not once turned, about 44 MB. */
        const val ROTATED_WIDTH = 4_000

        /** An idle limit that ends a stalled read soon and still lets a slow machine finish a healthy one. */
        const val IDLE_MS = 1_000L
        const val SHORT_IDLE_MS = 500L

        /** A limit whose parts are each long enough for a slow machine to copy a small photo. */
        const val COPY_MS = 3_000L

        /** Enough rounds of at least a millisecond for a send that waits several limits for its provider. */
        const val PATIENT_ROUNDS = 30_000
    }

    /** The dimensions one message uploads for the photos at [indices]. */
    private fun upload(vararg indices: Int) = "upload " + indices.joinToString { "${PICKED_WIDTH + it}x30" }

    /** Unprepared and prepared photos leave as one message in the picked order, and their copies go with it. */
    @Test
    fun unpreparedPhotosAreAcceptedThenSentInPickedOrder() =
        earlyPhotoConversation { fixture ->
            val slots = List(3) { fixture.photo(it) }
            val dim = "${PICKED_WIDTH + 1}x30"
            val prepared = PendingAttachment(ByteArray(8) { 1 }, "image/jpeg", "ready.jpg", dim = dim)
            fixture.send(slots, "holiday", prepared = mapOf("slot-1" to prepared))
            awaitUntil("operation finished") { "publish holiday" in fixture.events && fixture.operation == null }
            assertEquals(listOf("accepted", upload(0, 1, 2), "publish holiday"), fixture.events)
            assertTrue("the private copies are deleted", fixture.copies.isEmpty())
        }

    /** One photo sent early goes through the same journaled path, so it survives as several do. */
    @Test
    fun aSingleUnpreparedPhotoIsSentOnce() =
        earlyPhotoConversation { fixture ->
            fixture.send(listOf(fixture.photo(0)))
            awaitUntil("operation finished") { fixture.events.size == 3 && fixture.operation == null }
            assertEquals(listOf("accepted", upload(0), "publish null"), fixture.events)
        }

    /** A photo that cannot be read holds its message and is the only one named as failed. */
    @Test
    fun anUnreadablePhotoIsNamedAndCanBeSkippedOrRetried() =
        earlyPhotoConversation { fixture ->
            val slots = List(3) { fixture.photo(it) }
            PickedPhotoProvider.refused += "1"
            fixture.send(slots, "holiday")
            awaitUntil("message held") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            assertEquals(listOf("accepted"), fixture.events)
            val failed = requireNotNull(fixture.operation)
            assertEquals(
                listOf(CollectionItemState.QUEUED, CollectionItemState.FAILED, CollectionItemState.QUEUED),
                failed.items.map { it.state },
            )

            fixture.controller.retryCollectionChunk(failed.id, failed.chunks.single().id)
            awaitUntil("the retry to fail again") {
                val now = fixture.operation
                now?.phase == CollectionOperationPhase.BLOCKED && now.updatedAtMs > failed.updatedAtMs
            }
            assertEquals("nothing is sent without the person's choice", listOf("accepted"), fixture.events)

            fixture.controller.skipCollectionChunk(failed.id, failed.chunks.single().id)
            awaitUntil("operation finished") { "publish holiday" in fixture.events && fixture.operation == null }
            assertEquals(listOf("accepted", upload(0, 2), "publish holiday"), fixture.events)
        }

    /** Retry after the provider recovers sends the whole message. */
    @Test
    fun retryAfterTheProviderRecoversSendsEveryPhoto() =
        earlyPhotoConversation { fixture ->
            val slots = List(2) { fixture.photo(it) }
            PickedPhotoProvider.refused += "0"
            fixture.send(slots)
            awaitUntil("message held") { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            PickedPhotoProvider.refused.clear()
            val held = requireNotNull(fixture.operation)
            fixture.controller.retryCollectionChunk(held.id, held.chunks.single().id)
            awaitUntil("operation finished") { fixture.events.size == 3 && fixture.operation == null }
            assertEquals(listOf("accepted", upload(0, 1), "publish null"), fixture.events)
        }

    /** Clearing the app cache must not lose a journaled message's photos (they are not regenerable). */
    @Test
    fun aClearedCacheKeepsEveryPhotoAndSendsItOnce() =
        earlyPhotoConversation { fixture ->
            val slots = List(2) { fixture.photo(it) }
            val context = fixture.state.appContext
            fixture.journalEarlySend(slots)
            PickedPhotoProvider.refused += listOf("0", "1")
            context.cacheDir.deleteRecursively()

            fixture.state.restoreCollectionOperations(
                fixture.account,
                fixture.group,
                readable = { uri -> canReadCollectionUri(context, uri) },
            )
            val restored = requireNotNull(fixture.operation) { "the send is kept" }
            assertEquals(emptySet<String>(), restored.unrecoverableItemIds)

            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished") { fixture.events.size == 2 && fixture.operation == null }
            assertEquals(listOf(upload(0, 1), "publish null"), fixture.events)
        }

    /** After the process ends the message waits paused with every photo, though the picker's grants are gone. */
    @Test
    fun aRestartBeforePreparationKeepsEveryPhotoAndSendsItOnce() =
        earlyPhotoConversation { fixture ->
            val slots = List(2) { fixture.photo(it) }
            val context = fixture.state.appContext
            fixture.journalEarlySend(slots)
            PickedPhotoProvider.refused += listOf("0", "1")

            repeat(2) {
                fixture.state.restoreCollectionOperations(
                    fixture.account,
                    fixture.group,
                    readable = { uri -> canReadCollectionUri(context, uri) },
                )
            }
            val restored = requireNotNull(fixture.operation) { "the send is kept" }
            assertEquals(CollectionOperationPhase.PAUSED, restored.phase)
            assertEquals(emptySet<String>(), restored.unrecoverableItemIds)
            assertTrue(fixture.events.isEmpty())

            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished") { fixture.events.size == 2 && fixture.operation == null }
            assertEquals(listOf(upload(0, 1), "publish null"), fixture.events)
            assertTrue(fixture.copies.isEmpty())
            assertNull(fixture.state.toast)
        }

    /** After a restart a slow cloud photo is not taken for one the app may no longer read, and Resume sends it. */
    @Test
    fun aRestartKeepsASlowPhotoAndSkipsOnlyOneItMayNotRead() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            val slots = List(3) { fixture.photo(it) }
            val context = fixture.state.appContext
            PickedPhotoProvider.refused += listOf("0", "2")
            fixture.journalEarlySend(slots)
            PickedPhotoProvider.refused -= "0"
            PickedPhotoProvider.downloads["0"] = 3 * IDLE_MS

            fixture.state.restoreCollectionOperations(
                fixture.account,
                fixture.group,
                readable = { uri -> canReadCollectionUri(context, uri) },
                providerReadTimeoutMs = IDLE_MS,
            )
            val restored = requireNotNull(fixture.operation) { "the send is kept" }
            assertEquals(setOf("slot-2"), restored.unrecoverableItemIds)

            fixture.sender.resumeCollection(restored.id)
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.events.size == 2 && fixture.operation == null }
            assertEquals(listOf(upload(0, 1), "publish null"), fixture.events)
        }

    /** A composer Android saved before the send was accepted does not offer the same photos again after a restart. */
    @Test
    fun aSavedComposerDoesNotOfferTheRestoredPhotosAgain() =
        earlyPhotoConversation { fixture ->
            val slots = List(2) { fixture.photo(it) }
            fixture.journalEarlySend(slots)
            val composer = fixture.composerWith(slots).mediaDraftState
            awaitUntil("the composer's rows stored") { fixture.draftRows.size == slots.size }
            val (sources, leases) = fixture.keepEditorSources()

            val shelf = requireNotNull(composer.restorePersistedAttachments())
            assertEquals(emptyList<PendingMediaSlot>(), shelf.mediaSlots)
            assertTrue("no draft row brings a photo back", fixture.draftRows.isEmpty())
            assertEquals("the editor's copies are freed", listOf(null, null), leases.map(sources::lease))

            fixture.sender.resumeCollection(requireNotNull(fixture.operation).id)
            awaitUntil("operation finished") { fixture.events.size == 2 && fixture.operation == null }
            assertEquals(listOf(upload(0, 1), "publish null"), fixture.events)
        }

    /** A photo its camera stored sideways is sent upright at Original quality, not refused. */
    @Test
    fun aTurnedPhotoIsSentUprightAtOriginalQuality() =
        earlyPhotoConversation { fixture ->
            fixture.state.updateMediaQuality(MediaQuality.Original)
            fixture.send(listOf(PendingMediaSlot("slot-0", fixture.picker.addRotated("0", 40))))
            awaitUntil("operation finished") { fixture.events.size == 3 && fixture.operation == null }
            assertEquals("upload ${PickedPhotoProvider.ROTATED_HEIGHT}x40", fixture.events[1])
        }

    /** Photos that grow past one message while they are prepared move on to the next, and none is called failed. */
    @Test
    fun photosThatOutgrowTheirMessageAreSentInTheNextOne() =
        earlyPhotoConversation { fixture ->
            fixture.state.updateMediaQuality(MediaQuality.Original)
            val widths = List(4) { ROTATED_WIDTH + it }
            val slots = widths.map { PendingMediaSlot("slot-$it", fixture.picker.addRotated("$it", it)) }
            fixture.send(slots, "holiday")
            var failed = false
            awaitUntil("operation finished") {
                val now = fixture.operation
                failed = failed || now?.phase == CollectionOperationPhase.BLOCKED
                failed || (now == null && fixture.events.size > 1)
            }
            assertFalse("no photo is called failed", failed)
            val uploads = fixture.events.filter { it.startsWith("upload ") }.map { it.removePrefix("upload ") }
            assertTrue("one message could not hold them: $uploads", uploads.size > 1)
            assertEquals(widths.map { "${PickedPhotoProvider.ROTATED_HEIGHT}x$it" }, uploads.flatMap { it.split(", ") })
            val captions = fixture.events.filter { it.startsWith("publish ") }
            assertEquals(listOf("publish holiday") + List(uploads.size - 1) { "publish null" }, captions)
            assertTrue("the private copies are deleted", fixture.copies.isEmpty())
        }

    /** Large camera photos share an album at the size they will be sent in; other types count in full. */
    @Test
    fun albumsArePlannedForThePreparedSize() {
        val large = 12L * 1024 * 1024
        val prepared = estimatedPreparedPhotoBytes(large, "image/jpeg", MediaQuality.Standard)
        assertEquals(2048L * 2048L, prepared)
        assertEquals(large, estimatedPreparedPhotoBytes(large, "image/jpeg", MediaQuality.Original))
        assertNull(estimatedPreparedPhotoBytes(null, "image/jpeg", MediaQuality.Original))
        assertEquals(large, estimatedPreparedPhotoBytes(large, "image/gif", MediaQuality.Standard))
        assertEquals(2048L * 2048L, estimatedPreparedPhotoBytes(null, "image/jpeg", MediaQuality.Standard))
        assertNull(estimatedPreparedPhotoBytes(null, "image/png", MediaQuality.Standard))
        assertEquals(3_000L, estimatedPreparedPhotoBytes(1_000L, "image/heic", MediaQuality.High))
    }

    /** The shelf clears at once, and a draft row stored while Send was taking the photo does not bring it back. */
    @Test
    fun theComposerClearsAndKeepsNoSecondCopyOfASentPhoto() =
        earlyPhotoConversation { fixture ->
            PickedPhotoProvider.stallReads()
            val composer = fixture.composerWith(listOf(fixture.photo(0)))
            val draft = composer.mediaDraftState
            // Send copies its photos under this lock, so the composer stores its draft row before Send is accepted.
            val copying = CompletableDeferred<Unit>()
            launch { withSharedPlaintextWrite(captureSharedPlaintextWrite(fixture.account)) { copying.await() } }
            awaitUntil("Send available") {
                draft.isPreparing && !draft.blocksSend(composer.pendingMediaSlots, emptyList(), isReply = false)
            }
            composer.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
            PickedPhotoProvider.releaseReads()
            awaitUntil("the composer's row stored") { fixture.draftRows.size == 1 }
            assertEquals(1, composer.pendingMediaSlots.size)

            copying.complete(Unit)
            awaitUntil("operation finished") { fixture.events.size == 3 && fixture.operation == null }
            assertEquals(listOf("accepted true", upload(0), "publish holiday"), fixture.events)
            assertTrue(composer.pendingMediaSlots.isEmpty())
            awaitUntil("the row removed") { fixture.draftRows.isEmpty() }
        }

    /** Leaving the chat and coming back while Send copies its photos does not offer them a second time. */
    @Test
    fun aChatReopenedWhileItsPhotosAreCopiedDoesNotOfferThemAgain() =
        earlyPhotoConversation { fixture ->
            PickedPhotoProvider.stallReads()
            val slots = List(2) { fixture.photo(it) }
            val left = fixture.composerWith(slots)
            val copying = CompletableDeferred<Unit>()
            launch { withSharedPlaintextWrite(captureSharedPlaintextWrite(fixture.account)) { copying.await() } }
            awaitUntil("Send available") {
                val draft = left.mediaDraftState
                draft.isPreparing && !draft.blocksSend(left.pendingMediaSlots, emptyList(), isReply = false)
            }
            left.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
            left.mediaDraftState.dispose()
            val reopened = fixture.composerWith(slots).mediaDraftState
            PickedPhotoProvider.releaseReads()
            awaitUntil("both composers done") { fixture.draftRows.size == 2 && !reopened.early.passRunning }

            fixture.uploads.lock()
            copying.complete(Unit)
            awaitUntil("the send accepted") { fixture.events.isNotEmpty() && fixture.operation != null }
            awaitUntil("the first composer's rows removed") { fixture.draftRows.isEmpty() }
            val shelf = requireNotNull(reopened.restorePersistedAttachments())
            assertEquals(emptyList<PendingMediaSlot>(), shelf.mediaSlots)
            fixture.uploads.unlock()
            awaitUntil("operation finished") { fixture.operation == null }
            assertEquals(listOf("accepted true", upload(0, 1), "publish holiday"), fixture.events)
            assertTrue("no draft row brings a photo back", fixture.draftRows.isEmpty())
        }

    /** A cloud photo that takes several idle limits to download is still sent, as the composer would have waited. */
    @Test
    fun aSlowCloudPhotoIsStillSent() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            val slots = listOf(fixture.photo(0))
            PickedPhotoProvider.downloads["0"] = 3 * IDLE_MS
            fixture.send(slots, "holiday")
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.hasEnded }
            assertEquals(listOf("accepted", upload(0), "publish holiday"), fixture.events)
        }

    /** The composer's own reads of the photos it hands over fill the provider's worker slots, and the send waits. */
    @Test
    fun slowPhotosTheComposerWasReadingAreStillSent() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            val slots = List(5) { fixture.photo(it) }
            slots.indices.forEach { PickedPhotoProvider.downloads["$it"] = 3 * IDLE_MS }
            val composer = fixture.composerWith(slots)
            val draft = composer.mediaDraftState
            awaitUntil("Send available") {
                draft.isPreparing && !draft.blocksSend(composer.pendingMediaSlots, emptyList(), isReply = false)
            }
            composer.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.hasEnded }
            assertEquals(listOf("accepted true", upload(0, 1, 2, 3, 4), "publish holiday"), fixture.events)
        }

    /** Runs [block] while [count] of the provider's workers are busy with other reads, until it lets them go. */
    private suspend fun TestScope.holdingWorkers(
        count: Int,
        block: suspend (letGo: () -> Unit) -> Unit,
    ) {
        val busy = CountDownLatch(1)
        val holding = CountDownLatch(count)
        repeat(count) {
            launch(Dispatchers.IO) {
                runBoundedProviderRead(PATIENT_ROUNDS.toLong(), authority = PickedPhotoProvider.AUTHORITY) {
                    holding.countDown()
                    busy.await()
                }
            }
        }
        try {
            awaitUntil("$count workers busy") { holding.count == 0L }
            block(busy::countDown)
        } finally {
            busy.countDown()
        }
    }

    /**
     * However many photos stall, Send is held for one limit in total, not one for each photo or step. The composer is
     * still reading three of them, and another read holds the provider's last worker, so not even a photo's size is
     * answered. The album they make still stays together.
     */
    @Test
    fun stalledPhotosHoldSendForOneSharedLimit() =
        earlyPhotoConversation(providerReadTimeoutMs = COPY_MS) { fixture ->
            val slots = List(6) { PendingMediaSlot("slot-$it", fixture.picker.add("$it", mediaType = "image/jpeg")) }
            PickedPhotoProvider.stallReads()
            val composer = fixture.composerWith(slots)
            val draft = composer.mediaDraftState
            awaitUntil("Send available") {
                draft.isPreparing && !draft.blocksSend(composer.pendingMediaSlots, emptyList(), isReply = false)
            }
            awaitUntil("the composer reading") { PickedPhotoProvider.opens.get() == MAX_WORKERS_PER_AUTHORITY - 1 }
            holdingWorkers(1) {
                val startedAt = System.nanoTime()
                composer.sendWithCaption("holiday", { fixture.events += "accepted $it" }, keepPdfMetadata = emptySet())
                awaitUntil("the send accepted", PATIENT_ROUNDS) { "accepted true" in fixture.events }
                val heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                assertTrue("Send was held for ${heldMs}ms by six stalled photos", heldMs < 2 * COPY_MS)
                assertEquals("one message", 1, requireNotNull(fixture.operation).chunks.size)
            }
        }

    /** The wait for a free worker counts toward the first byte's limit, so the two never add up to two long waits. */
    @Test
    fun waitingForAWorkerAndTheFirstByteShareOneLimit() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            holdingWorkers(MAX_WORKERS_PER_AUTHORITY) { letGo ->
                PickedPhotoProvider.stallReads()
                fixture.send(listOf(fixture.photo(0)))
                awaitUntil("the send accepted", PATIENT_ROUNDS) { "accepted" in fixture.events }
                val acceptedAt = System.nanoTime()
                val waitedMs = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - acceptedAt) }
                val limitMs = composerFirstByteTimeoutMs(IDLE_MS)
                awaitUntil("half the limit spent waiting", PATIENT_ROUNDS) { waitedMs() >= limitMs / 2 }
                assertEquals("no worker was free", 0, PickedPhotoProvider.opens.get())
                letGo()
                awaitUntil("message held", PATIENT_ROUNDS) { fixture.hasEnded }
                val endedMs = waitedMs()
                assertTrue("the photo was read once a worker was free", PickedPhotoProvider.opens.get() > 0)
                assertTrue("the failure took ${endedMs}ms to show", endedMs < limitMs + 2 * IDLE_MS)
            }
        }

    /** One slow cloud photo does not use up the limit: those behind it still get private copies while Send is held. */
    @Test
    fun aSlowFirstPhotoLeavesTimeToCopyTheOthers() =
        earlyPhotoConversation(providerReadTimeoutMs = COPY_MS) { fixture ->
            val slots = List(3) { fixture.photo(it) }
            PickedPhotoProvider.downloads["0"] = 2 * COPY_MS
            val startedAt = System.nanoTime()
            fixture.send(slots, "holiday")
            awaitUntil("the send accepted", PATIENT_ROUNDS) { "accepted" in fixture.events }
            val heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            val accepted = requireNotNull(fixture.operation)
            val inPicker = accepted.items.map { Uri.parse(it.uri).authority == PickedPhotoProvider.AUTHORITY }
            assertEquals("only the slow photo has no copy", listOf(true, false, false), inPicker)
            assertTrue("Send was held for ${heldMs}ms by one slow photo", heldMs < 2 * COPY_MS)

            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.hasEnded }
            assertEquals(listOf("accepted", upload(0, 1, 2), "publish holiday"), fixture.events)
        }

    /** A provider that never answers still ends in a visible failure, which Retry sends once it has recovered. */
    @Test
    fun aDeadProviderStillFailsVisiblyAndCanBeRetried() =
        earlyPhotoConversation(providerReadTimeoutMs = SHORT_IDLE_MS) { fixture ->
            val slots = List(3) { fixture.photo(it) }
            PickedPhotoProvider.stallReads()
            fixture.send(slots)
            val startedAt = System.nanoTime()
            awaitUntil("message held", PATIENT_ROUNDS) { fixture.operation?.phase == CollectionOperationPhase.BLOCKED }
            val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            // Only the first photo gets the long wait: a provider that let it down is not waited for again and again.
            val twoLongWaitsMs = 2 * composerFirstByteTimeoutMs(SHORT_IDLE_MS)
            assertTrue("the failure took ${waitedMs}ms to show", waitedMs < twoLongWaitsMs)
            val held = requireNotNull(fixture.operation)
            assertTrue(held.items.all { it.state == CollectionItemState.FAILED })
            assertEquals(listOf("accepted"), fixture.events)

            PickedPhotoProvider.stopStalling()
            fixture.controller.retryCollectionChunk(held.id, held.chunks.single().id)
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.operation == null }
            assertEquals(listOf("accepted", upload(0, 1, 2), "publish null"), fixture.events)
        }

    /** Cancel ends the long wait for a photo at once and stops its read. */
    @Test
    fun cancelInterruptsTheWaitForAPhoto() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            PickedPhotoProvider.stallReads()
            fixture.send(listOf(fixture.photo(0)))
            awaitUntil("the photo read again after acceptance", PATIENT_ROUNDS) { fixture.readsAfterAcceptance }
            val startedAt = System.nanoTime()
            fixture.controller.cancelCollection(requireNotNull(fixture.operation).id)
            awaitUntil("the cancelled send ended", PATIENT_ROUNDS) {
                fixture.operation == null && !PickedPhotoProvider.readsHeld
            }
            val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("Cancel took ${waitedMs}ms", waitedMs < composerFirstByteTimeoutMs(IDLE_MS) / 2)
            assertEquals(listOf("accepted"), fixture.events)
        }

    /** Switching accounts ends the long wait for a photo too, and the send waits paused for its own account. */
    @Test
    fun anAccountSwitchInterruptsTheWaitAndPausesTheSend() =
        earlyPhotoConversation(providerReadTimeoutMs = IDLE_MS) { fixture ->
            PickedPhotoProvider.stallReads()
            fixture.send(listOf(fixture.photo(0)), "summer")
            awaitUntil("the photo read again after acceptance", PATIENT_ROUNDS) { fixture.readsAfterAcceptance }
            val startedAt = System.nanoTime()
            fixture.activateAccount("another account")
            awaitUntil("the send paused and its read stopped", PATIENT_ROUNDS) {
                fixture.operation?.phase == CollectionOperationPhase.PAUSED && !PickedPhotoProvider.readsHeld
            }
            val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("the switch took ${waitedMs}ms", waitedMs < composerFirstByteTimeoutMs(IDLE_MS) / 2)
            assertEquals(listOf("accepted"), fixture.events)

            PickedPhotoProvider.stopStalling()
            fixture.activateAccount(fixture.account)
            fixture.sender.resumeCollection(requireNotNull(fixture.operation).id)
            awaitUntil("operation finished", PATIENT_ROUNDS) { fixture.operation == null }
            assertEquals(listOf("accepted", upload(0), "publish summer"), fixture.events)
        }
}
