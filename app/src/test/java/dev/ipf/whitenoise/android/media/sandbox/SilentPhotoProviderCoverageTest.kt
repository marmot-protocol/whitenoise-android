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

    /** A late end is refused even when the timer that should have cancelled the read never ran. */
    @Test
    fun aStreamThatEndsLateIsRefusedWithoutItsTimer() {
        provider.prepareHalfPhoto()
        startSilentRead("stalled", deadlineMs = WAIT_MS)
        // The copy has set its deadline by the time it has taken this much, so the clock moves after that.
        awaitTrue("the first half is read") { provider.halfTaken }

        ShadowSystemClock.advanceBy(Duration.ofMillis(WAIT_MS + 1))
        finishSilentReads()

        assertEquals("half a photo is not a photo", listOf(null), results.map { it?.length })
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

    /** Reads a photo of [name] within [deadlineMs] and returns its bytes as text. */
    private fun read(
        name: String,
        deadlineMs: Long = DEADLINE_MS,
    ): String? =
        MediaSourceAccess(context, providerDeadlineMs = deadlineMs).use { sources ->
            sources.withUriInput(resolver, Uri.parse("content://$AUTHORITY/$name")) { input ->
                ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes().decodeToString() }
            }
        }

    /** Starts reading a photo that never finishes and waits until the provider has the call. */
    private fun startSilentRead(
        name: String = "silent",
        deadlineMs: Long = DEADLINE_MS,
    ) {
        val calls = provider.opened.size
        threads += Thread { results += runCatching { read(name, deadlineMs) }.getOrNull() }.apply { start() }
        awaitTrue("the provider has the call") { provider.opened.size == calls + 1 }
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
         * pipe can hold, so writing it ends only after the reader has taken a part of it.
         */
        fun prepareHalfPhoto() {
            assertEquals(0, ProcessBuilder("mkfifo", halfPhotoPipe.path).start().waitFor())
            // Opened for both directions, so that neither end waits for the other to be opened.
            val writer = RandomAccessFile(halfPhotoPipe, "rw")
            thread(isDaemon = true) {
                writer.use {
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
    }
}
