package dev.ipf.whitenoise.android.ui.conversation

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerImageOffer
import dev.ipf.whitenoise.android.ui.conversation.media.materializeReceiveContentImageUri
import dev.ipf.whitenoise.android.ui.conversation.media.safeGetType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #3715: image drops never block on the provider, keep the limit, and never stage after losing ownership. #6385:
 * every type lookup and copy runs behind the provider watchdog with the provider's worker limit, so a stalled paste,
 * keyboard GIF or drop is reported unreadable after the idle limit and Send is usable again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceiveContentImportCoverageTest {
    // Robolectric builds the test instance before it sets up this test's application, so anything bound to the
    // application is resolved lazily from inside the test.
    private val context by lazy { ApplicationProvider.getApplicationContext<Context>() }
    private val provider = CountingImageProvider()
    private val stuck = CountDownLatch(1)
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val pasteDir by lazy { OutgoingMediaDirs.composerPaste(context.noBackupFilesDir) }
    private val discarded = Collections.synchronizedList(mutableListOf<Uri>())
    private val delivered = mutableListOf<ComposerImageDropResult>()
    private val dropImport by lazy { newImport(HEALTHY_TIMEOUT_MS) }

    /** Registers the drop source's provider and a stream supplier for each of its images. */
    @Before
    fun registerDropSource() {
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
        ShadowContentResolver.registerProviderInternal(STUCK_AUTHORITY, provider)
        // Robolectric serves openInputStream from registered suppliers, never from a provider's openFile.
        (1..MAX_DROP_INDEX).forEach { index ->
            shadowOf(context.contentResolver).registerInputStreamSupplier(dropUri(index), provider::openSource)
        }
    }

    /** Frees every stalled provider call, cancels the imports and empties the paste cache. */
    @After
    fun cancelImports() {
        stuck.countDown()
        scope.cancel()
        ShadowContentResolver.reset()
        pasteDir.deleteRecursively()
    }

    /** The type lookup and the copy run on watchdog workers while the main thread keeps running other work. */
    @Test
    fun providerTypeAndStreamRunOffMainWhileMainKeepsRunning() {
        val answering = CountDownLatch(1)
        val answer = CountDownLatch(1)
        provider.onType = {
            answering.countDown()
            answer.await(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        importDrop(listOf(dropUri(1)))
        awaitMain("the type lookup") { answering.count == 0L }

        // While the provider is still answering, the main thread runs other work and reports the import.
        var sentinelRan = false
        Handler(Looper.getMainLooper()).post { sentinelRan = true }
        idleMain()
        assertTrue(sentinelRan)
        assertTrue(dropImport.isImporting)
        assertEquals("the stream is opened only after the type lookup answers", 0, provider.openCalls.get())
        answer.countDown()
        finish()

        assertTrue("no provider call may run on the main thread", Looper.getMainLooper().thread !in provider.threads)
        assertEquals(1, provider.openCalls.get())
        val result = delivered.single()
        assertEquals(1, result.localUris.size)
        assertEquals(0, result.unreadableCount)
        assertEquals(listOf(IMAGE_BYTES.toList()), pasteDir.listFiles().orEmpty().map { it.readBytes().toList() })
    }

    /** A copy that finishes after the chat changed is never staged and is deleted. */
    @Test
    fun lateResultAfterChatChangeIsDroppedAndItsCopyDeleted() {
        var current = true
        val copying = holdOpens()

        importDrop(listOf(dropUri(1)), isCurrent = { current })
        awaitMain("the copy to start") { copying.entered.count == 0L }
        current = false
        copying.release.countDown()
        finish()

        assertTrue(delivered.isEmpty())
        assertEquals(1, discarded.size)
        assertTrue(pasteDir.listFiles().isNullOrEmpty())
    }

    /** Leaving the screen while the provider answers the type lookup stages nothing and opens nothing. */
    @Test
    fun cancellingWithTheScreenStagesNothing() {
        provider.onType = { dropImport.cancel() }
        importDrop(listOf(dropUri(1)))
        finish()

        assertEquals("the lookup was in flight when the import was cancelled", 1, provider.typeCalls.get())
        assertTrue(delivered.isEmpty())
        assertEquals(0, provider.openCalls.get())
        assertTrue(pasteDir.listFiles().isNullOrEmpty())
    }

    /** The keyboard's read access is kept while its image is copied and handed back once, after the last read. */
    @Test
    fun accessIsHandedBackOnceAfterTheCopy() {
        val copying = holdOpens()
        var finished = 0
        dropImport.import(imageOffer(listOf(dropUri(1))) { finished++ }, 10, { 0 }, { true }) { delivered += it }
        awaitMain("the copy to start") { copying.entered.count == 0L }
        assertEquals("the copy still needs the access", 0, finished)
        copying.release.countDown()
        finish()

        assertEquals(1, delivered.single().localUris.size)
        assertEquals(1, finished)
    }

    /** Leaving the screen, a stalled provider and a full shelf hand the access back too. */
    @Test
    fun accessIsHandedBackWhenNothingIsStaged() {
        var finished = 0
        dropImport.import(imageOffer(listOf(dropUri(1))) { finished++ }, 1, { 1 }, { true }) { delivered += it }
        finish()
        assertEquals("a full shelf", 1, finished)

        val stalling = newImport(STALL_TIMEOUT_MS)
        provider.onType = { stuck.await(WAIT_MS, TimeUnit.MILLISECONDS) }
        stalling.import(imageOffer(listOf(dropUri(2))) { finished++ }, 10, { 0 }, { true }) { delivered += it }
        finish(stalling)
        assertEquals("a stalled provider", 2, finished)

        provider.onType = { dropImport.cancel() }
        dropImport.import(imageOffer(listOf(dropUri(3))) { finished++ }, 10, { 0 }, { true }) { delivered += it }
        finish()
        assertEquals("a closed screen", 3, finished)
    }

    /** A release that fails still frees the reserved places and Send, and the images stay staged. */
    @Test
    fun aFailingReleaseLeavesNothingBehind() {
        dropImport.import(imageOffer(listOf(dropUri(1))) { throw SecurityException("gone") }, 10, { 0 }, { true }) {
            delivered += it
        }
        finish()
        assertEquals(1, delivered.single().localUris.size)

        importDrop(listOf(dropUri(2)), maxItems = 1)
        finish()
        assertEquals("the first import holds no place", 1, delivered.last().localUris.size)
    }

    /** A keyboard names its GIF's type, which stands in when its provider only knows unnamed bytes or nothing. */
    @Test
    fun theDeclaredTypeStandsInForAProviderThatDoesNotKnowIt() {
        listOf("application/octet-stream", null).forEach { type ->
            provider.type = type
            importDrop(listOf(dropUri(1)), declaredMime = "image/gif")
            finish()
            val copy = delivered.last().localUris.single()
            assertTrue("$type: $copy", copy.toString().endsWith(".gif"))
        }

        provider.type = "video/mp4"
        importDrop(listOf(dropUri(1)), declaredMime = "image/gif")
        finish()
        assertEquals("another type named by the provider is kept", 2, delivered.size)
    }

    /** A drop takes only as many images as the combined attachment limit still allows. */
    @Test
    fun dropAdmitsOnlyWhatFitsTheCombinedLimit() {
        importDrop((1..3).map(::dropUri), maxItems = 3, stagedCount = { 2 })
        finish()

        val result = delivered.single()
        assertEquals(listOf(dropUri(1)), result.admission.accepted)
        assertEquals(2, result.admission.droppedCount)
        assertEquals(1, result.localUris.size)
    }

    /** A drop on a full shelf is reported over the limit without asking the provider anything. */
    @Test
    fun fullShelfReportsTheDropWithoutAskingTheProvider() {
        importDrop((1..3).map(::dropUri), maxItems = 2, stagedCount = { 2 })
        finish()

        val result = delivered.single()
        assertTrue(result.admission.accepted.isEmpty())
        assertEquals(3, result.admission.droppedCount)
        assertEquals(0, provider.typeCalls.get())
    }

    /** A second drop is refused while the first still holds every slot it reserved for its copies. */
    @Test
    fun concurrentDropsShareTheLimitThroughReservations() {
        val copying = holdOpens()
        importDrop(listOf(dropUri(1), dropUri(2)), maxItems = 2)
        awaitMain("the first drop to copy") { copying.entered.count == 0L }
        importDrop(listOf(dropUri(3)), maxItems = 2)
        awaitMain("the second drop's result") { delivered.isNotEmpty() }

        val refused = delivered.single()
        assertTrue(refused.localUris.isEmpty())
        assertEquals(1, refused.admission.droppedCount)
        assertEquals("the refused drop never asks the provider", 2, provider.typeCalls.get())

        copying.release.countDown()
        finish()
        assertEquals(2, delivered.sumOf { it.localUris.size })
    }

    /** A shelf filled by another path while a drop copies trims the result and deletes the extra copy. */
    @Test
    fun shelfFilledDuringCopyTrimsTheResultAndDeletesTheExtraCopy() {
        var staged = 0
        val copying = holdOpens()

        importDrop(listOf(dropUri(1), dropUri(2)), maxItems = 2, stagedCount = { staged })
        awaitMain("the copy to start") { copying.entered.count == 0L }
        staged = 1
        copying.release.countDown()
        finish()

        val result = delivered.single()
        assertEquals(1, result.localUris.size)
        assertEquals(1, result.admission.accepted.size)
        assertEquals(1, result.admission.droppedCount)
        assertEquals(1, discarded.size)
        assertEquals(1, pasteDir.listFiles().orEmpty().size)
    }

    /** A source whose open, read or close fails is reported unreadable and leaves no file behind. */
    @Test
    fun providerOpenReadAndCloseFailuresLeaveNoTemporaryPasteFiles() {
        val failingStreams: List<Pair<String, () -> InputStream>> =
            listOf(
                "open" to { throw IOException("provider open failed") },
                "read" to { HeaderThenFailureStream() },
                "close" to {
                    object : ByteArrayInputStream(IMAGE_BYTES) {
                        /** Fails the close after every byte was read. */
                        override fun close() {
                            super.close()
                            throw IOException("provider close failed")
                        }
                    }
                },
            )
        for ((kind, factory) in failingStreams) {
            delivered.clear()
            discarded.clear()
            provider.streamFactory = factory

            importDrop(listOf(dropUri(1)))
            finish()

            val result = delivered.single()
            assertTrue("failed $kind must not stage a URI", result.localUris.isEmpty())
            assertEquals("failed $kind must report unreadable", 1, result.unreadableCount)
            assertTrue("failed $kind must not hand off a URI", discarded.isEmpty())
            assertTrue("failed $kind must leave pasteDir empty", pasteDir.listFiles().isNullOrEmpty())
        }
    }

    /**
     * A provider that never answers a type lookup makes that image unreadable after the idle limit, frees Send, and
     * is not asked about the batch's other image or asked to open either one.
     */
    @Test
    fun stalledTypeLookupReportsTheImagesUnreadableWithoutOpeningThem() {
        val drop = newImport(STALL_TIMEOUT_MS)
        provider.onType = { stuck.await(WAIT_MS, TimeUnit.MILLISECONDS) }

        drop.import(imageOffer(listOf(dropUri(1), dropUri(2))), 10, { 0 }, { true }) { delivered += it }
        finish(drop)

        val result = delivered.single()
        assertTrue(result.localUris.isEmpty())
        assertEquals(2, result.unreadableCount)
        assertEquals("a stalled provider is asked once per batch", 1, provider.typeCalls.get())
        assertEquals("an image without a type is never opened", 0, provider.openCalls.get())
    }

    /**
     * An image whose type lookup stalls keeps its place under the limit, so the readable image after it stages, the
     * last one is reported over the limit, and the images reported added are exactly the staged ones.
     */
    @Test
    fun stalledImageKeepsItsPlaceUnderTheLimitAndIsReportedUnreadable() {
        val drop = newImport(STALL_TIMEOUT_MS)
        val stalled = Uri.parse("content://$STUCK_AUTHORITY/images/mixed")
        provider.onType = { uri -> if (uri == stalled) stuck.await(WAIT_MS, TimeUnit.MILLISECONDS) }

        drop.import(imageOffer(listOf(stalled, dropUri(1), dropUri(2))), 2, { 0 }, { true }) { delivered += it }
        finish(drop)

        val result = delivered.single()
        assertEquals(listOf(stalled, dropUri(1)), result.admission.accepted)
        assertEquals(1, result.admission.droppedCount)
        assertEquals(1, result.unreadableCount)
        assertEquals(1, result.localUris.size)
        assertEquals(
            "images reported added must be the staged ones",
            result.localUris.size,
            result.admission.accepted.size - result.unreadableCount,
        )
    }

    /** A copy whose stream never finishes is reported unreadable after the idle limit, and its partial file deleted. */
    @Test
    fun stalledCopyReportsTheImageUnreadableAndDeletesItsPartialFile() {
        val drop = newImport(STALL_TIMEOUT_MS)
        provider.streamFactory = {
            object : ByteArrayInputStream(IMAGE_BYTES) {
                /** Hangs after every byte was read, as a wedged provider's close does, ignoring interrupts. */
                override fun close() {
                    stuck.awaitUninterruptibly(WAIT_SECONDS)
                    super.close()
                }
            }
        }

        drop.import(imageOffer(listOf(dropUri(1))), 10, { 0 }, { true }) { delivered += it }
        finish(drop)

        val result = delivered.single()
        assertTrue(result.localUris.isEmpty())
        assertEquals(1, result.unreadableCount)
        // The provider is still stuck in close(), so only the watchdog's abort can have deleted the partial copy.
        awaitMain("the abandoned partial copy to be deleted") { pasteDir.listFiles().isNullOrEmpty() }
    }

    /** A copy that the provider finishes after the import gave up on it is deleted when it arrives. */
    @Test
    fun copyThatFinishesAfterTheIdleLimitIsDeletedOnArrival() {
        val late = File(context.cacheDir, "late-copy.png")
        val drop =
            ComposerImageDropImport(
                scope = scope,
                resolveMime = { "image/png" },
                materialize = { _, _ ->
                    stuck.awaitUninterruptibly(WAIT_SECONDS)
                    late.writeBytes(IMAGE_BYTES)
                    Uri.fromFile(late)
                },
                discard = { copy ->
                    discarded += copy
                    File(requireNotNull(copy.path)).delete()
                },
                providerReadTimeoutMs = STALL_TIMEOUT_MS,
            )

        drop.import(imageOffer(listOf(dropUri(1))), 10, { 0 }, { true }) { delivered += it }
        finish(drop)
        assertEquals(1, delivered.single().unreadableCount)
        stuck.countDown()

        awaitMain("the late copy to be discarded") { discarded.isNotEmpty() && !late.exists() }
        assertEquals(listOf(Uri.fromFile(late)), discarded.toList())
    }

    /** A copy that keeps delivering bytes is not cut off, even when it takes longer than the idle limit in all. */
    @Test
    fun slowCopyThatKeepsDeliveringBytesIsNotCutOff() {
        val drop = newImport(TRICKLE_TIMEOUT_MS)
        provider.streamFactory = { TrickleStream(IMAGE_BYTES, delayMs = TRICKLE_TIMEOUT_MS / 4) }

        drop.import(imageOffer(listOf(dropUri(1))), 10, { 0 }, { true }) { delivered += it }
        finish(drop)

        val result = delivered.single()
        assertEquals(0, result.unreadableCount)
        assertEquals(1, result.localUris.size)
    }

    /**
     * Once four reads from one provider are stuck, that provider's worker limit refuses the next drop at once: the
     * image is unreadable without the provider being asked again.
     */
    @Test
    fun providerWithFourStuckReadsIsRefusedAtOnce() {
        val drop = newImport(STALL_TIMEOUT_MS)
        // Interrupts cannot free these reads, so their workers stay busy, as a wedged provider's do.
        provider.onType = { stuck.awaitUninterruptibly(WAIT_SECONDS) }
        val stuckUris = (1..STUCK_READS).map { Uri.parse("content://$STUCK_AUTHORITY/images/$it") }

        stuckUris.forEach { uri -> drop.import(imageOffer(listOf(uri)), 10, { 0 }, { true }) { delivered += it } }
        finish(drop)
        assertEquals(STUCK_READS, provider.typeCalls.get())

        delivered.clear()
        drop.import(imageOffer(listOf(Uri.parse("content://$STUCK_AUTHORITY/images/next"))), 10, { 0 }, { true }) {
            delivered += it
        }

        // The import starts undispatched, so a refusal that needs no wait has finished before import() returns.
        assertFalse("the refused drop must not wait for the provider", drop.isImporting)
        assertEquals(1, delivered.single().unreadableCount)
        assertEquals("the refused read never reaches the provider", STUCK_READS, provider.typeCalls.get())
    }

    /** The synchronous receive-content decision must not reach a provider; the screen must not copy inline. */
    @Test
    fun receiverAndScreenKeepProviderIpcOffTheCallback() {
        val conversation = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        val receiver = appModuleSource("$conversation/composer/ComposerImageReceiver.kt")
        listOf("safeGetType", "contentResolver", "openInputStream", "getType").forEach { call ->
            assertFalse("the composer's image receiver calls $call", call in receiver)
        }
        val screen =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt") +
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationBottomBarSlot.kt")
        assertFalse(screen.contains("materializeReceiveContentImageUri"))
        assertTrue(screen.contains("attachments.imageDropImport.import("))
    }

    /**
     * Tests shorten the idle limit; pin the screen's importer to the default one, with no longer first-byte wait,
     * since a paste or drop has nothing the person can remove to free Send.
     */
    @Test
    fun productionImportKeepsTheDefaultIdleLimit() {
        val source = appModuleSource(DROP_IMPORT)
        assertTrue(
            "the default must stay the shared idle limit",
            "providerReadTimeoutMs: Long = DEFAULT_PROVIDER_READ_TIMEOUT_MS" in source,
        )
        assertFalse("a paste or drop must not wait the longer first-byte limit", "firstByteTimeoutMs" in source)
        assertFalse(
            "the screen's importer must keep the default idle limit",
            "providerReadTimeoutMs" in source.functionBody("rememberComposerImageDropImport"),
        )
    }

    /** A drop importer over the test provider and paste cache that gives up on a read after [timeoutMs]. */
    private fun newImport(timeoutMs: Long) =
        ComposerImageDropImport(
            scope = scope,
            resolveMime = { uri -> safeGetType(context.contentResolver, uri) },
            materialize = { uri, mime ->
                materializeReceiveContentImageUri(context, uri, mime, isAppOwnedProvider = { false })
            },
            discard = { copy ->
                discarded += copy
                pasteDir.listFiles { file -> file.name == copy.lastPathSegment }?.forEach(File::delete)
            },
            providerReadTimeoutMs = timeoutMs,
        )

    /** An offer of [uris] that names no type of its own. */
    private fun imageOffer(
        uris: List<Uri>,
        release: () -> Unit = {},
    ) = ComposerImageOffer(uris, release = release)

    /** Imports [uris] through the shared importer, collecting each delivered result. */
    private fun importDrop(
        uris: List<Uri>,
        maxItems: Int = 10,
        stagedCount: () -> Int = { 0 },
        isCurrent: () -> Boolean = { true },
        declaredMime: String? = null,
    ) = dropImport.import(ComposerImageOffer(uris, declaredMime), maxItems, stagedCount, isCurrent) { delivered += it }

    /** Holds every stream open until the returned gate's release; its entered latch drops at the first open. */
    private fun holdOpens(): Gate {
        val gate = Gate()
        provider.onOpen = {
            gate.entered.countDown()
            gate.release.await(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        return gate
    }

    /** Runs main-thread work until [drop] has no import left. */
    private fun finish(drop: ComposerImageDropImport = dropImport) {
        awaitMain("the import to finish") { !drop.isImporting }
    }

    /** Idles the main looper until [condition] holds, failing after [WAIT_MS] of real time. */
    private fun awaitMain(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (true) {
            idleMain()
            if (condition()) return
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun dropUri(index: Int): Uri = Uri.parse("content://$AUTHORITY/images/$index")

    /** A pair of latches: [entered] when the provider call starts, [release] to let it finish. */
    private class Gate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    /** Serves a short header, then fails the read. */
    private class HeaderThenFailureStream : InputStream() {
        private var servedHeader = false

        /** Single-byte reads always fail. */
        override fun read(): Int = throw IOException("provider read failed")

        /** Serves the first four bytes once, then fails. */
        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (servedHeader) throw IOException("provider read failed")
            servedHeader = true
            IMAGE_BYTES.copyInto(b, off, 0, minOf(len, 4))
            return minOf(len, 4)
        }
    }

    /** Delivers [bytes] one at a time, [delayMs] apart. */
    private class TrickleStream(
        private val bytes: ByteArray,
        private val delayMs: Long,
    ) : InputStream() {
        private var next = 0

        /** Waits [delayMs], then returns the next byte or the end of the stream. */
        override fun read(): Int {
            if (next >= bytes.size) return -1
            Thread.sleep(delayMs)
            return bytes[next++].toInt() and BYTE_MASK
        }

        /** Delivers at most one byte per call, so each one reaches the watchdog as progress. */
        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int {
            if (len == 0) return 0
            val byte = read()
            if (byte < 0) return -1
            b[off] = byte.toByte()
            return 1
        }
    }

    /**
     * A source app's provider that counts its type lookups and stream opens on whichever thread runs them; [onType]
     * and [onOpen] run inside a lookup or an open.
     */
    private class CountingImageProvider : ContentProvider() {
        val typeCalls = AtomicInteger()
        val openCalls = AtomicInteger()
        val threads: MutableSet<Thread> = Collections.synchronizedSet(mutableSetOf())

        @Volatile var onType: (Uri) -> Unit = {}

        /** What the provider says its files are, or null when it does not know. */
        @Volatile var type: String? = "image/png"

        @Volatile var onOpen: () -> Unit = {}

        @Volatile var streamFactory: () -> InputStream = { ByteArrayInputStream(IMAGE_BYTES) }

        /** Nothing to set up. */
        override fun onCreate() = true

        /** Answers [type] for every image after running [onType]. */
        override fun getType(uri: Uri): String? {
            typeCalls.incrementAndGet()
            threads += Thread.currentThread()
            onType(uri)
            return type
        }

        /** Opens the next stream from [streamFactory] after running [onOpen]. */
        fun openSource(): InputStream {
            openCalls.incrementAndGet()
            threads += Thread.currentThread()
            onOpen()
            return streamFactory()
        }

        /** No metadata. */
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        /** Read-only. */
        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        /** Read-only. */
        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0

        /** Read-only. */
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0
    }

    private companion object {
        const val AUTHORITY = "dev.test.dropsource"

        /** Its own provider identity, so the reads it leaves stuck never count against [AUTHORITY]'s worker limit. */
        const val STUCK_AUTHORITY = "dev.test.dropsource.stuck"
        const val DROP_IMPORT = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/ComposerImageDropImport.kt"
        const val MAX_DROP_INDEX = 3
        const val STUCK_READS = 4
        const val HEALTHY_TIMEOUT_MS = 10_000L
        const val STALL_TIMEOUT_MS = 300L

        /** Each of the trickle's bytes arrives a quarter of this limit apart, so the whole copy takes longer. */
        const val TRICKLE_TIMEOUT_MS = 1_000L
        const val WAIT_MS = 5_000L
        const val POLL_MS = 5L
        const val BYTE_MASK = 0xFF
        val IMAGE_BYTES = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
    }
}
