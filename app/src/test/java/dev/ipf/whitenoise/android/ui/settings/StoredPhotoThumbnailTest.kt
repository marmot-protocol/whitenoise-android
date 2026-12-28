package dev.ipf.whitenoise.android.ui.settings

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.media.sandbox.BindingFixture
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaFileDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaFileSource
import dev.ipf.whitenoise.android.media.sandbox.MediaProbe
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachmentSource
import dev.ipf.whitenoise.android.ui.medialibrary.historyEntry
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Manage storage photo row decodes its pixels from the listing's own target, without paging the chat's attachment
 * history, and only a photo without pixels still scans history for its thumbhash placeholder (#4848).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StoredPhotoThumbnailTest {
    @get:Rule val composeRule = createComposeRule()

    private val decoder = RecordingDecoder()

    /** Routes every still-image decode through the recording transport. */
    @Before
    fun installDecoder() = IsolatedMediaDecoder.installTestTransport(decoder)

    /** Puts back the transport the test application installs. */
    @After
    fun restoreDecoder() = IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)

    /** A photo row draws decoded pixels without reading a single page of the chat's attachment history. */
    @Test fun aPhotoRowDecodesWithoutScanningChatHistory() {
        val native = StoredPhotoNative(PHOTO)
        val thumbnail = render(native, photo(PHOTO.size.toLong()))
        assertEquals("the row must draw the decoded pixels", DECODED_WIDTH, thumbnail.width)
        assertEquals("the photo must come from MarmotKit's copy", listOf(PHOTO.size.toLong()), decoder.inputSizes())
        assertEquals("no history page may be read", emptyList<String>(), native.historyCalls())
    }

    /** The photo reaches the decoder as its private lease file, never as an array, and the lease is gone after. */
    @Test fun aPhotoReachesTheDecoderAsItsLeaseFileNotAsBytes() {
        val native = StoredPhotoNative(PHOTO)
        val thumbnail = render(native, photo(PHOTO.size.toLong()))
        assertEquals("the row must draw the decoded pixels", DECODED_WIDTH, thumbnail.width)
        assertEquals("no decode may be handed the photo as an array", emptyList<Int>(), decoder.byteInputs)
        val lease = decoder.fileInputs.single()
        assertEquals("the decoder reads the whole retained photo", PHOTO.size.toLong(), lease.length)
        assertFalse("the lease is deleted once the decode returns", lease.file.exists())
    }

    /** A photo too large to decode here still paints the thumbhash its history entry carries. */
    @Test fun aPhotoWithoutPixelsStillPaintsItsThumbhash() {
        val hash = checkNotNull(Thumbhash.encodeBase64(Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)))
        val native = StoredPhotoNative(PHOTO, thumbhash = hash)
        val oversized = photo(OVERSIZED_BYTES)
        val thumbnail = render(native, oversized)
        assertTrue("the placeholder is the thumbhash, not decoded pixels", thumbnail.width != DECODED_WIDTH)
        assertEquals("nothing over the budget is decoded", emptyList<Long>(), decoder.inputSizes())
        assertTrue("the thumbhash comes from the history entry", native.historyCalls().isNotEmpty())
    }

    /**
     * A photo whose lease is still opening when an account reset replaces the image lane's session never reaches a
     * worker of the new session, is never even read for admission, and its lease is still deleted.
     */
    @Test fun aLeaseOpenedAcrossAnAccountResetReachesNoWorker() {
        val workers = BindingFixture(ApplicationProvider.getApplicationContext(), validReplyAt = { true })
        val lane = IsolatedMediaTransport(workers, "images", spares = 0)
        IsolatedMediaDecoder.installTestTransport(lane)
        val opening = CountDownLatch(1)
        val resetDone = CountDownLatch(1)
        val native =
            StoredPhotoNative(PHOTO) {
                opening.countDown()
                resetDone.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        val appState = native.install(emptyAppState())
        val leases = File(appState.diskMediaCache.siblingCacheRoot(), MediaCacheDirs.NATIVE_ATTACHMENT_LEASES)
        val row = photo(PHOTO.size.toLong())
        var thumbnail: ImageBitmap? = null
        val digested = AtomicBoolean(false)
        MediaFileSource.beforeDigestForTest = { digested.set(true) }
        try {
            composeRule.setContent {
                thumbnail = rememberStoredAttachmentThumbnail(appState, row, StoredAttachmentKind.Photo)
            }
            idleUntil { opening.count == 0L }
            val lease = leases.listFiles().orEmpty().single()
            // What resetting the decoder for an account switch does to the image lane's retained transport.
            lane.invalidateSession()
            lane.activateSession()
            resetDone.countDown()
            idleUntil { thumbnail != null || native.historyCalls().isNotEmpty() }
            assertEquals("the old lease starts no worker", 0, synchronized(workers.bindings) { workers.bindings.size })
            assertFalse("the lease is deleted", lease.exists())
            assertFalse("the retired decoder never reads the lease", digested.get())
        } finally {
            MediaFileSource.beforeDigestForTest = null
            resetDone.countDown()
            workers.dieAll()
            lane.close()
        }
    }

    /** A video row that waits for its turn in the decoder leaves every load slot to the photo rows. */
    @Test fun aWaitingVideoLeavesThePhotoSlotsFree() {
        val appState = StoredPhotoNative(PHOTO).install(emptyAppState())
        val video = cachedVideo()
        val turn = CountDownLatch(1)
        decoder.videoTurn = turn
        var thumbnail: ImageBitmap? = null
        try {
            composeRule.setContent {
                val row = photo(PHOTO.size.toLong())
                thumbnail = rememberStoredAttachmentThumbnail(appState, row, StoredAttachmentKind.Video)
            }
            idleUntil { decoder.videosAsked.get() == 1 }
            assertTrue("the waiting video must hold no slot", loadsFinished())
            turn.countDown()
            idleUntil { thumbnail != null }
        } finally {
            turn.countDown()
            EphemeralPlaybackStore.forgetFile(video)
            video.delete()
        }
    }

    /** The app's cached copy of the video whose message the fixture's history holds. */
    private fun cachedVideo(): File {
        val reference = (historyEntry(1).attachment as MediaAttachmentOutcomeFfi.Accepted).reference
        val message = STORED_PHOTO_MESSAGE
        return runBlocking {
            materializeVideoAttachmentSource(
                context = ApplicationProvider.getApplicationContext(),
                messageIdHex = message,
                attachmentIndex = 0,
                reference = reference,
                owner = PlaybackAttachmentOwner(ACCOUNT_REF, STORED_PHOTO_GROUP, message, STORED_PHOTO_SOURCE, 0),
            ) { AttachmentPlaintext.Bytes(PHOTO) }
        }
    }

    /** An over-budget photo whose history entry has no thumbhash resolves once, so a scroll-back reads no history. */
    @Test fun anOverBudgetPhotoWithoutThumbhashReadsHistoryOnce() {
        val native = StoredPhotoNative(PHOTO)
        val cache = scrollBack(native)
        assertEquals("only the first appearance reads history", 1, native.historyPages())
        assertNotNull("the found absence of a thumbhash is kept", cache[PHOTO_KEY])
    }

    /** A thumbhash lookup that failed is not kept, so the row looks again when it scrolls back. */
    @Test fun aFailedThumbhashLookupRetriesOnScrollBack() {
        val native = StoredPhotoNative(PHOTO, historyAvailable = false)
        val cache = scrollBack(native)
        assertEquals("the failed lookup is tried again", 2, native.historyPages())
        assertNull("a failed lookup is not kept", cache[PHOTO_KEY])
    }

    /**
     * Shows an over-budget photo row under one list cache until its first history read has finished, scrolls it out
     * and back in, and returns the cache once the returning row's own load, if it starts one, has finished too.
     *
     * Nothing here waits on time: a load holds one of the rows' load slots from before its history read until the read
     * returns, then frees it on Main and publishes and stores its result in that same turn, with no suspension in
     * between, so every slot being free again after a read means that load has finished.
     * The row scrolls out and back in as one change of its key, which drops the old row and composes a fresh one: a
     * hide and a show written separately can reach Compose in one frame, and then the row never leaves at all. An
     * effect composed after the row runs after the row's own producer has started, so seeing it run again proves the
     * returning row has either taken its cached result or taken a slot.
     */
    private fun scrollBack(native: StoredPhotoNative): StoredThumbnailCache {
        val appState = native.install(emptyAppState())
        val cache = StoredThumbnailCache()
        val row = photo(OVERSIZED_BYTES)
        var appearance by mutableIntStateOf(1)
        var appearances = 0
        composeRule.setContent {
            CompositionLocalProvider(LocalStoredThumbnails provides cache) {
                key(appearance) {
                    rememberStoredAttachmentThumbnail(appState, row, StoredAttachmentKind.Photo)
                    LaunchedEffect(Unit) { appearances++ }
                }
            }
        }
        idleUntil { native.historyPages() == 1 && loadsFinished() }
        // Applied as its own snapshot, so Compose hears of it at once rather than through the process-wide global
        // write observer, which an earlier test in this JVM may have left without a running consumer.
        Snapshot.withMutableSnapshot { appearance = 2 }
        idleUntil { appearances == 2 }
        idleUntil(::loadsFinished)
        assertEquals("every native call names this attachment", emptyList<String>(), native.unexpected)
        return cache
    }

    /** Whether no row holds a load slot, so every load that started has stored its result. */
    private fun loadsFinished(): Boolean = StoredThumbnailLoads.availablePermits == STORED_THUMBNAIL_LOAD_SLOTS

    /** Idles the main looper until [done], failing after the test's timeout. */
    private fun idleUntil(done: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            done()
        }

    /** The row cache keeps only a result with something to draw, so a row that drew nothing retries on scroll-back. */
    @Test fun theRowCacheKeepsNoEmptyResult() {
        val cache = StoredThumbnailCache()
        val placeholder = StoredThumbnail(thumbhash = "hash")
        cache["empty"] = StoredThumbnail()
        cache["placeholder"] = placeholder
        assertNull("an empty result is not kept", cache["empty"])
        assertEquals("a thumbhash alone is kept", placeholder, cache["placeholder"])
    }

    /**
     * Composes one photo row's thumbnail over [native] and waits, idling the main looper, until it draws something or
     * the row asks MarmotKit about another attachment, which fails the test.
     */
    private fun render(
        native: StoredPhotoNative,
        attachment: StoredAttachment,
    ): ImageBitmap {
        val appState = native.install(emptyAppState())
        var thumbnail: ImageBitmap? = null
        composeRule.setContent {
            thumbnail = rememberStoredAttachmentThumbnail(appState, attachment, StoredAttachmentKind.Photo)
        }
        composeRule.waitUntil(TIMEOUT_MS) {
            shadowOf(Looper.getMainLooper()).idle()
            thumbnail != null || native.unexpected.isNotEmpty()
        }
        assertEquals("every native call names this attachment", emptyList<String>(), native.unexpected)
        return checkNotNull(thumbnail)
    }

    /** A still-image transport that records what each decode was handed and answers with a fixed bitmap. */
    private class RecordingDecoder : MediaDecodeTransport {
        val byteInputs = CopyOnWriteArrayList<Int>()
        val fileInputs = CopyOnWriteArrayList<FileInput>()
        val videosAsked = AtomicInteger()

        @Volatile var videoTurn = CountDownLatch(0)

        /** The size of every input a decode was handed, whatever form it came in. */
        fun inputSizes(): List<Long> = byteInputs.map(Int::toLong) + fileInputs.map(FileInput::length)

        /** Records the file and its length as each decode saw it, and returns the fixed bitmap. */
        override fun fileDecoder() =
            MediaFileDecoder { file, _ ->
                fileInputs += FileInput(file, file.length())
                decoded()
            }

        /** Records the size of an in-memory input and returns the fixed bitmap. */
        override fun decode(
            bytes: ByteArray,
            edge: Int,
            oriented: Boolean,
            operation: Int,
        ): Bitmap {
            byteInputs += bytes.size
            return decoded()
        }

        /** Counts a video's request, then holds it until [videoTurn] comes. */
        override fun probe(
            file: File,
            edge: Int,
            poster: Boolean,
        ): MediaProbe? {
            videosAsked.incrementAndGet()
            return if (videoTurn.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) MediaProbe(3, 2, 1L, decoded()) else null
        }

        /** Rows never inspect, so no inspection is offered. */
        override fun inspect(bytes: ByteArray): ImageInspection? = null

        /** The bitmap every decode returns, sized unlike any thumbhash placeholder. */
        fun decoded(): Bitmap = Bitmap.createBitmap(DECODED_WIDTH, 2, Bitmap.Config.ARGB_8888)
    }

    /** One file a decode was handed, with its length at that moment. */
    private data class FileInput(
        val file: File,
        val length: Long,
    )

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val DECODED_WIDTH = 3
        const val OVERSIZED_BYTES = 33L * 1024L * 1024L
        val PHOTO = ByteArray(2_500) { it.toByte() }
        val PHOTO_KEY = mediaCacheKey(ACCOUNT_REF, STORED_PHOTO_GROUP, STORED_PHOTO_MESSAGE, 0)

        /** A listing row for this fixture's photo, declaring [bytes]. */
        fun photo(bytes: Long) =
            StoredAttachment(
                groupIdHex = STORED_PHOTO_GROUP,
                messageIdHex = STORED_PHOTO_MESSAGE,
                sourceMessageIdHex = STORED_PHOTO_SOURCE,
                attachmentIndex = 0,
                bytes = bytes,
                mediaType = "image/png",
                receivedAtSeconds = 1_700_000_000L,
            )
    }
}
