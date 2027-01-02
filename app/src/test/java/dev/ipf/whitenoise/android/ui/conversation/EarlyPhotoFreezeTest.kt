package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ATTACHMENT_CHUNK_MAX_ITEMS
import dev.ipf.whitenoise.android.state.AttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.state.awaitAttachmentCollectionJournal
import dev.ipf.whitenoise.android.state.awaitPausedCollection
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The early send owns the only copies of the picked photos when a conversation freezes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EarlyPhotoFreezeTest {
    /** An upload in progress settles normally without taking later photos with it. */
    @Test
    fun freezeDuringUploadKeepsTheNextMessageForResume() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            started.complete(Unit)
            release.await()
        }) { fixture ->
            val slots = List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { fixture.photo(it) }
            fixture.send(slots, caption = "only once")
            awaitUntil("the first upload") { started.isCompleted }
            fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
            release.complete(Unit)
            awaitUntil("first message accepted") { "publish only once" in fixture.events }
            val paused = requireNotNull(fixture.operation)
            assertTrue(paused.paused)
            assertTrue(fixture.copies.isNotEmpty())
            fixture.sender.resumeCollection(paused.id)
            awaitUntil("both messages sent") { fixture.operation == null }
            assertEquals(1, fixture.events.count { it == "publish only once" })
            val uploads = fixture.events.filter { it.startsWith("upload ") }
            assertEquals(2, uploads.size)
            val dimensions = uploads.flatMap { it.removePrefix("upload ").split(", ") }
            assertEquals(slots.indices.map { "${PICKED_WIDTH + it}x30" }, dimensions)
        }
    }

    /** Removing a pending bubble and removing a failed bubble exclude the same photos from Resume. */
    @Test
    fun deletePendingBubbleBeforeResumeSendsOnlyLaterPhotos() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            started.complete(Unit)
            release.await()
        }) { fixture ->
            fixture.send(List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { fixture.photo(it) })
            awaitUntil("first photo uploading") { started.isCompleted }
            val registry = fixture.state.attachmentCollections
            registry.invalidateConversation(fixture.account, fixture.group)
            val id = requireNotNull(fixture.operation).id
            val controller = fixture.controller
            try {
                val row = controller.optimisticMessages.values.single()
                assertEquals(MessageStatus.Pending, row.status)
                assertTrue(controller.deleteMessage(row.record))
            } finally {
                release.complete(Unit)
            }
            fixture.sender.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
            awaitUntil("later photos sent") { fixture.operation == null }
            val uploads = fixture.events.filter { it.startsWith("upload ") }
            assertEquals("upload ${PICKED_WIDTH + ATTACHMENT_CHUNK_MAX_ITEMS}x30", uploads.last())
            assertEquals(1, fixture.events.count { it.startsWith("publish ") })
        }
    }

    /** Estimated sizes are not sufficient to claim a single-message detached dictation. */
    @Test
    fun detachedSendCannotClaimAnEarlyPhotoEvenWhenItFitsTheInitialPlan() {
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeSeed = { release.await() }) { fixture ->
            fixture.send(listOf(fixture.photo(0)))
            try {
                awaitUntil("photo registered") { fixture.operation != null }
                val collections = fixture.state.detachedStagedSends.collections
                assertEquals(1, requireNotNull(fixture.operation).chunks.size)
                assertFalse(collections.isOneMessage(fixture.state, fixture.dictation(), emptySet()))
            } finally {
                release.complete(Unit)
            }
            awaitUntil("ordinary send finished") { fixture.operation == null && "publish null" in fixture.events }
        }
    }

    /** A paused send may still own a live upload. Discard must withdraw it before forgetting the operation. */
    @Test
    fun discardDuringPausedUploadStopsTheMessage() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            started.complete(Unit)
            release.await()
        }) { fixture ->
            fixture.send(List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { fixture.photo(it) })
            awaitUntil("first photo uploading") { started.isCompleted }
            fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
            val paused = requireNotNull(fixture.operation)
            assertTrue(paused.paused && paused.canDiscard)
            try {
                fixture.controller.cancelCollection(paused.id, discardPausedOnly = true)
                assertTrue(fixture.controller.optimisticMessages.isEmpty())
            } finally {
                release.complete(Unit)
            }
            awaitUntil("photos released") { fixture.operation == null && fixture.copies.isEmpty() }
            testScheduler.advanceUntilIdle()
            assertTrue(fixture.events.none { it.startsWith("publish ") })
        }
    }

    /** After a failed upload the paused runner has exited, so Discard must finish the file itself. */
    @Test
    fun discardAfterPausedUploadFailsReleasesAllPhotos() = discardFailedUpload(fromBubble = false)

    /** Discarding just the failed bubble must not send those photos again when the person resumes. */
    @Test
    fun discardFailedBubbleBeforeResumeSendsOnlyLaterPhotos() = discardFailedUpload(fromBubble = true)

    /** Fail the first upload after the pause, then discard either the row or the entire operation. */
    private fun discardFailedUpload(fromBubble: Boolean) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            if (started.complete(Unit)) {
                release.await()
                throw java.io.IOException("upload failed")
            }
        }) { fixture ->
            fixture.send(List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { fixture.photo(it) })
            awaitUntil("upload started") { started.isCompleted }
            val registry = fixture.state.attachmentCollections
            registry.invalidateConversation(fixture.account, fixture.group)
            val id = requireNotNull(fixture.operation).id
            release.complete(Unit)
            val controller = fixture.controller
            awaitUntil("upload failed") {
                controller.optimisticMessages.values.any { it.status == MessageStatus.Failed }
            }
            assertTrue(registry.awaitPausedCollection(id) != null)
            if (fromBubble) {
                controller.discardFailedSend(controller.optimisticMessages.values.single())
                fixture.sender.resumeCollection(id) { CollectionTokenStatus.NOT_ACCEPTED }
                awaitUntil("later photos sent") { fixture.operation == null }
                val uploads = fixture.events.filter { it.startsWith("upload ") }
                assertEquals(listOf("upload ${PICKED_WIDTH + ATTACHMENT_CHUNK_MAX_ITEMS}x30"), uploads)
            } else {
                controller.cancelCollection(id, discardPausedOnly = true)
                assertTrue(controller.optimisticMessages.isEmpty())
                assertTrue(fixture.operation == null)
                assertTrue(fixture.events.none { it.startsWith("publish ") })
            }
            awaitUntil("failed photos released") { fixture.copies.isEmpty() }
        }
    }

    /** Resume while the original runner still owns the first upload cannot start a second runner. */
    @Test
    fun resumeWhileUploadingWaitsForTheFirstRunner() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            started.complete(Unit)
            release.await()
        }) { fixture ->
            val slots = List(ATTACHMENT_CHUNK_MAX_ITEMS + 1) { fixture.photo(it) }
            fixture.send(slots)
            awaitUntil("first upload in progress") { started.isCompleted }
            fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
            fixture.sender.resumeCollection(requireNotNull(fixture.operation).id)
            try {
                testScheduler.advanceUntilIdle()
                assertTrue(requireNotNull(fixture.operation).paused)
            } finally {
                release.complete(Unit)
            }
            awaitUntil("resume completed") { fixture.operation == null }
            val uploads = fixture.events.filter { it.startsWith("upload ") }
            assertEquals(2, uploads.size)
            assertEquals("upload ${PICKED_WIDTH + ATTACHMENT_CHUNK_MAX_ITEMS}x30", uploads.last())
        }
    }

    /** A freeze while preparing the optimistic message withdraws its row without skipping the photo. */
    @Test
    fun freezeDuringSeedingWaitsForResume() {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeSeed = {
            started.complete(Unit)
            release.await()
        }) { fixture ->
            fixture.send(listOf(fixture.photo(0)), caption = "first words")
            awaitUntil("seeding the photo") { started.isCompleted }
            val seed = requireNotNull(fixture.operation?.nextChunk)
            assertEquals(CollectionChunkState.PREPARING, seed.state)
            assertNull(seed.clientToken)
            fixture.state.attachmentCollections.invalidateConversation(fixture.account, fixture.group)
            release.complete(Unit)
            awaitUntil("withdrawal or unexpected upload") {
                val next = fixture.operation?.nextChunk
                val replanned = next?.state == CollectionChunkState.PLANNED && next.clientToken == null
                fixture.events.size > 1 || (replanned && fixture.controller.optimisticMessages.isEmpty())
            }
            assertEquals(listOf("accepted"), fixture.events)
            assertTrue(fixture.controller.optimisticMessages.isEmpty())
            val paused = requireNotNull(fixture.operation)
            assertTrue(paused.paused)
            awaitAttachmentCollectionJournal()
            val journaled =
                AttachmentCollectionJournal(fixture.state.appContext.noBackupFilesDir)
                    .read(paused.accountRef, paused.groupIdHex)
                    .single()
            val next = requireNotNull(journaled.nextChunk)
            assertTrue(journaled.paused)
            assertEquals(seed.id, next.id)
            assertEquals(CollectionChunkState.PLANNED, next.state)
            assertNull(next.clientToken)
            fixture.sender.resumeCollection(paused.id)
            awaitUntil("photo sent") { fixture.operation == null }
            assertEquals(listOf("accepted", "upload ${PICKED_WIDTH}x30", "publish first words"), fixture.events)
        }
    }
}
