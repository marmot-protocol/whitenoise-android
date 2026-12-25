package dev.ipf.whitenoise.android.media.sandbox

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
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
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        awaitOwnTimer()
        finishSilentReads()
        assertEquals(listOf(null), results.toList())
    }

    /** The same holds for a photo whose stream stops after its first bytes, which closing it does not end. */
    @Test
    fun aStreamThatStopsHalfWayDoesNotRefuseTheOthers() {
        startSilentRead("stalled")
        awaitTrue("the first byte is read") { provider.stalled?.let { FileInputStream(it.fd).available() } == 0 }

        assertEquals(listOf("first", "second"), listOf(read("first"), read("second")))
        awaitOwnTimer()
        finishSilentReads()
        assertEquals("half a photo is not a photo", listOf(null), results.toList())
    }

    /** A late end is refused even when the timer that should have cancelled the read never ran. */
    @Test
    fun aStreamThatEndsLateIsRefusedWithoutItsTimer() {
        startSilentRead("stalled", deadlineMs = WAIT_MS)
        awaitTrue("the first byte is read") { provider.stalled?.let { FileInputStream(it.fd).available() } == 0 }
        // Lets the read take its start time, which it does right after the first byte.
        Thread.sleep(DEADLINE_MS)

        ShadowSystemClock.advanceBy(Duration.ofMillis(WAIT_MS + 1))
        finishSilentReads()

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

    /** Gives a silent read's own timer time to cancel it, which may happen a little after the hand-over. */
    private fun awaitOwnTimer() = Thread.sleep(DEADLINE_MS)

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

        /** The provider's end of the stream that stops half-way. */
        @Volatile var stalled: RandomAccessFile? = null

        /** Blocks inside the open of "silent" until [release]. */
        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor {
            val name = checkNotNull(uri.lastPathSegment)
            opened += name
            if (name == "silent") release.await(WAIT_MS, TimeUnit.MILLISECONDS)
            if (name == "stalled") return stalledStream()
            val file = File.createTempFile("photo", ".jpg", checkNotNull(context).cacheDir).apply { writeText(name) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        /** A stream that delivers one byte and then nothing until [release]. */
        private fun stalledStream(): ParcelFileDescriptor {
            val pipe = File(checkNotNull(context).cacheDir, "stalled-photo").apply { delete() }
            assertEquals(0, ProcessBuilder("mkfifo", pipe.path).start().waitFor())
            // Opened for both directions, so that neither end waits for the other to be opened.
            val writer = RandomAccessFile(pipe, "rw").apply { write(1) }.also { stalled = it }
            Thread {
                release.await(WAIT_MS, TimeUnit.MILLISECONDS)
                writer.close()
            }.start()
            return ParcelFileDescriptor.open(pipe, ParcelFileDescriptor.MODE_READ_ONLY)
        }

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

        /** The running read and the three given-up ones. */
        const val MOST_READS = 4
    }
}
