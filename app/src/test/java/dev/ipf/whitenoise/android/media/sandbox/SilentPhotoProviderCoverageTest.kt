package dev.ipf.whitenoise.android.media.sandbox

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Invariant gate: a photo provider that stops answering costs only its own photo (#6337). */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class SilentPhotoProviderCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val resolver: ContentResolver get() = context.contentResolver
    private val provider = SilentProvider()
    private val threads = mutableListOf<Thread>()
    private val results = CopyOnWriteArrayList<String?>()
    private val failures = CopyOnWriteArrayList<Throwable>()

    /** Registers the provider all photos of a test come from. */
    @Before
    fun registerProvider() {
        val info = ProviderInfo().apply { authority = AUTHORITY }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
    }

    /** Lets every silent call return, because admission is shared by the whole process. */
    @After
    fun releaseProvider() {
        provider.firstBytes.countDown()
        provider.release.countDown()
        threads.forEach { it.join(WAIT_MS) }
    }

    /** The photo whose open never returns fails, and the photos picked with it are read. */
    @Test
    fun aPhotoThatNeverOpensDoesNotRefuseTheOthers() {
        startSilentRead()

        assertEquals(listOf("first", "second"), listOf(read("first"), read("second")))
        awaitTrue("the read of the unopened photo is cancelled") { provider.silentSignal?.isCanceled == true }
        finishSilentReads()
        assertEquals(listOf(null), results.toList())
    }

    /** The same holds for a photo whose stream stops after its first bytes, which closing it does not end. */
    @Test
    fun aStreamThatStopsHalfWayDoesNotRefuseTheOthers() {
        provider.prepareHalfPhoto()
        startSilentRead("stalled")
        awaitTrue("the first half is read") { provider.halfTaken }

        assertEquals(listOf("first", "second"), listOf(read("first"), read("second")))
        // The timer closes the file right after it cancels the read, and an opened file no longer passes the signal on.
        awaitTrue("the read of the half photo is given up") { provider.halfPhoto?.valid() == false }
        finishSilentReads()
        assertEquals("half a photo is not a photo", listOf(null), results.map { it?.length })
    }

    /**
     * A stream whose first bytes come late and that ends after the read's limit is refused, even when the timer that
     * should have cancelled the read never ran. The limit counts from admission, not from the first bytes.
     */
    @Test
    fun aStreamThatEndsAfterItsLimitIsRefusedWithoutItsTimer() {
        provider.prepareHalfPhoto(firstBytesLate = true)
        // The real timer is far off, as if another provider held it up, and the test moves the read's clock itself.
        startSilentRead("stalled", deadlineMs = WAIT_MS)
        ShadowSystemClock.advanceBy(Duration.ofMillis(WAIT_MS * FIRST_BYTES_TENTHS / TENTHS))
        provider.firstBytes.countDown()
        // Writing the half ends only after the copy has taken its first bytes, so the clock moves again after them.
        awaitTrue("the first half is read") { provider.halfTaken }

        // Past the limit counted from admission, but within one counted from the first bytes.
        ShadowSystemClock.advanceBy(Duration.ofMillis(WAIT_MS * (END_TENTHS - FIRST_BYTES_TENTHS) / TENTHS))
        finishSilentReads()

        assertEquals("a photo that ended after its limit is not a photo", listOf(null), results.map { it?.length })
    }

    /**
     * A read that pauses between admission and calling the provider gets no extra time for it: a stream that ends
     * after the limit counted from admission is refused, even without its timer.
     */
    @Test
    fun aPauseAfterAdmissionDoesNotLengthenTheRead() {
        provider.prepareHalfPhoto()
        // The real timer is far off, as if another provider held it up, and the test moves the read's clock itself.
        val sources = MediaSourceAccess(context, providerDeadlineMs = PAUSED_DEADLINE_MS)
        startPausedRead("stalled", sources, pauseMs = PAUSED_DEADLINE_MS * FIRST_BYTES_TENTHS / TENTHS)
        awaitTrue("the first half is read") { provider.halfTaken }

        // Past the limit counted from admission, but within one counted from the end of the pause.
        ShadowSystemClock.advanceBy(Duration.ofMillis(PAUSED_DEADLINE_MS * (END_TENTHS - FIRST_BYTES_TENTHS) / TENTHS))
        finishSilentReads()

        assertEquals("a photo that ended after its limit is not a photo", listOf(null), results.map { it?.length })
    }

    /** The timer of a read that paused after admission still gives the read up at the limit counted from admission. */
    @Test
    fun aPauseAfterAdmissionDoesNotDelayTheTimer() {
        val sources = MediaSourceAccess(context, providerDeadlineMs = PAUSED_DEADLINE_MS)
        val reader = startPausedRead("silent", sources, pauseMs = PAUSED_DEADLINE_MS - TIMER_LEFT_MS)

        // A timer counted from the end of the pause would wait the whole limit, far longer than this.
        awaitTrue("the read is given up at its limit") { provider.silentSignal?.isCanceled == true || !reader.isAlive }
        provider.release.countDown()
        reader.join(WAIT_MS)
        assertEquals(listOf(null), results.toList())
    }

    /**
     * A read whose limit passes while it waits to set its timer ends there: it starts no timer that could cancel it
     * and never calls the provider.
     */
    @Test
    fun aReadPastItsLimitBeforeItsTimerNeverCallsTheProvider() {
        val sources = MediaSourceAccess(context, providerDeadlineMs = PAUSED_DEADLINE_MS)
        val reader = startPausedRead("first", sources, pauseMs = PAUSED_DEADLINE_MS)

        reader.join(WAIT_MS)
        assertEquals("the provider is never called", emptyList<String>(), provider.opened.toList())
        assertEquals("no timer cancels the read", emptyList<String>(), failures.map { it.javaClass.simpleName })
        assertEquals(listOf(null), results.toList())
    }

    /** Given-up reads keep a thread each, so only a few may exist, and reading works again when they return. */
    @Test
    fun silentReadsStayBounded() {
        repeat(MOST_READS) { startSilentRead() }

        assertNull("no further read may start", read("refused"))
        assertEquals(MOST_READS, provider.opened.size)
        finishSilentReads()
        assertEquals("first", read("first"))
    }

    /** A read that found every place taken stops keeping others out as soon as one earlier read returns. */
    @Test
    fun oneReturnedReadIsEnoughToReadAgain() {
        val admission = ProviderAdmission()
        val silent = List(MOST_READS) { checkNotNull(admission.acquire(SHORT_READ_MS)) }
        assertNull("every place is taken", admission.acquire(SHORT_READ_MS))

        silent.first().end()

        assertNotNull(admission.acquire(SHORT_READ_MS))
    }

    /** Ending a read twice frees one place, so the limit cannot grow. */
    @Test
    fun endingTwiceFreesOnePlace() {
        val admission = ProviderAdmission()
        val silent = List(MOST_READS) { checkNotNull(admission.acquire(SHORT_READ_MS)) }
        repeat(2) { silent.first().end() }

        assertNotNull(admission.acquire(SHORT_READ_MS))
        assertNull(admission.acquire(SHORT_READ_MS))
    }

    /** Reads a photo of [name] through [sources], within [deadlineMs] unless given, and returns its bytes as text. */
    private fun read(
        name: String,
        deadlineMs: Long = DEADLINE_MS,
        sources: MediaSourceAccess = MediaSourceAccess(context, providerDeadlineMs = deadlineMs),
    ): String? =
        sources.use {
            it.withUriInput(resolver, Uri.parse("content://$AUTHORITY/$name")) { input ->
                ParcelFileDescriptor.AutoCloseInputStream(input).use { stream -> stream.readBytes().decodeToString() }
            }
        }

    /** Starts reading a photo of [name] through [sources] on a thread that [finishSilentReads] waits for. */
    private fun startRead(
        name: String,
        sources: MediaSourceAccess,
    ): Thread =
        Thread {
            results += runCatching { read(name, sources = sources) }.onFailure(failures::add).getOrNull()
        }.also {
            threads += it
            it.start()
        }

    /** Starts reading a photo that never finishes and waits until the provider has the call. */
    private fun startSilentRead(
        name: String = "silent",
        deadlineMs: Long = DEADLINE_MS,
    ) {
        val calls = provider.opened.size
        startRead(name, MediaSourceAccess(context, providerDeadlineMs = deadlineMs))
        awaitTrue("the provider has the call") { provider.opened.size == calls + 1 }
    }

    /**
     * Starts reading [name] through [sources] and holds the read where it sets its timer, after admission and before
     * the provider call, while the read's clock moves on by [pauseMs]. The source's own monitor does the holding.
     */
    private fun startPausedRead(
        name: String,
        sources: MediaSourceAccess,
        pauseMs: Long,
    ): Thread =
        synchronized(sources) {
            startRead(name, sources).also { reader ->
                awaitTrue("the admitted read waits to set its timer") { reader.waitsToSetItsTimer() }
                ShadowSystemClock.advanceBy(Duration.ofMillis(pauseMs))
            }
        }

    /** Whether this read thread is blocked where an admitted read sets its timer. */
    private fun Thread.waitsToSetItsTimer(): Boolean {
        val blocked = state == Thread.State.BLOCKED
        return blocked && stackTrace.any { it.methodName == "registerTimeout" }
    }

    /** Waits a bounded time for [condition], named by [what]. */
    private fun awaitTrue(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(what, condition())
    }

    /** Lets the provider answer at last and waits for the abandoned reads to end. */
    private fun finishSilentReads() {
        assertTrue("the silent reads are still out", threads.all { it.isAlive })
        provider.release.countDown()
        threads.forEach { it.join(WAIT_MS) }
        assertTrue(threads.none { it.isAlive })
    }

    /** Serves a photo's name as its content, except for one photo it never opens and one that stops half-way. */
    class SilentProvider : ContentProvider() {
        val opened = CopyOnWriteArrayList<String>()

        val release = CountDownLatch(1)

        /** Cancelled when the read of "silent" is given up. */
        @Volatile var silentSignal: CancellationSignal? = null

        private val halfPhotoPipe by lazy { File(checkNotNull(context).cacheDir, "stalled-photo") }

        /** Whether the reader has taken most of what "stalled" delivers. */
        @Volatile var halfTaken = false

        /** Lets "stalled" deliver its first bytes, at once unless [prepareHalfPhoto] was asked to hold them. */
        val firstBytes = CountDownLatch(1)

        /** The file the reader was given for "stalled", which stops being valid once it is closed. */
        @Volatile var halfPhoto: FileDescriptor? = null

        /** Keeps the reader's [signal], which the default version drops, then opens the photo. */
        override fun openTypedAssetFile(
            uri: Uri,
            mimeTypeFilter: String,
            opts: Bundle?,
            signal: CancellationSignal?,
        ): AssetFileDescriptor? {
            if (uri.lastPathSegment == "silent") silentSignal = signal
            return openTypedAssetFile(uri, mimeTypeFilter, opts)
        }

        /** Blocks inside the open of "silent" until [release]. */
        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor {
            val name = checkNotNull(uri.lastPathSegment)
            opened += name
            if (name == "silent") release.await(WAIT_MS, TimeUnit.MILLISECONDS)
            if (name == "stalled") return openHalfPhoto()
            val file = File.createTempFile("photo", ".jpg", checkNotNull(context).cacheDir).apply { writeText(name) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        /**
         * Sets up a stream that delivers half a photo and then nothing until [release]. The half is larger than a
         * pipe can hold, so writing it ends only after the reader has taken a part of it. With [firstBytesLate],
         * nothing is delivered until [firstBytes] is opened.
         */
        fun prepareHalfPhoto(firstBytesLate: Boolean = false) {
            if (!firstBytesLate) firstBytes.countDown()
            assertEquals(0, ProcessBuilder("mkfifo", halfPhotoPipe.path).start().waitFor())
            // Opened for both directions, so that neither end waits for the other to be opened.
            val writer = RandomAccessFile(halfPhotoPipe, "rw")
            thread(isDaemon = true) {
                writer.use {
                    firstBytes.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    it.write(ByteArray(HALF_PHOTO_BYTES))
                    halfTaken = true
                    release.await(WAIT_MS, TimeUnit.MILLISECONDS)
                }
            }
        }

        /** Opens the stream of [prepareHalfPhoto] for the reader. */
        private fun openHalfPhoto(): ParcelFileDescriptor =
            ParcelFileDescriptor
                .open(halfPhotoPipe, ParcelFileDescriptor.MODE_READ_ONLY)
                .also { halfPhoto = it.fileDescriptor }

        /** The provider needs no set-up. */
        override fun onCreate() = true

        /** Every file it offers is a photo. */
        override fun getType(uri: Uri) = "image/jpeg"

        /** A read asks for no file name or size. */
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0
    }

    private companion object {
        const val AUTHORITY = "silent.photo.provider"

        /** Short, because each silent read has to pass its deadline before the next one is admitted. */
        const val DEADLINE_MS = 400L
        const val SHORT_READ_MS = 20L
        const val WAIT_MS = 10_000L

        /** Four times what a pipe holds on Linux and macOS. */
        const val HALF_PHOTO_BYTES = 256 * 1024

        /** The running read and the three given-up ones. */
        const val MOST_READS = 4

        /** Long enough that the real timer stays far off while the test moves the read's clock past the limit. */
        const val PAUSED_DEADLINE_MS = 60_000L

        /** What a read's timer has left after the pause, long enough for the provider to get the call first. */
        const val TIMER_LEFT_MS = 1_000L

        /** The first bytes come at seven tenths of the read's limit and the stream ends at eleven tenths. */
        const val TENTHS = 10L
        const val FIRST_BYTES_TENTHS = 7L
        const val END_TENTHS = 11L
    }
}
