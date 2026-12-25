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
import java.io.File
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
        // The silent read is cancelled by its own timer, which may run a little after the hand-over.
        Thread.sleep(DEADLINE_MS)
        finishSilentReads()
        assertEquals(listOf(null), results.toList())
    }

    /** The same holds for a stream that stops after its first bytes, which closing it does not end on a phone. */
    @Test
    fun aStreamThatStopsHalfWayDoesNotRefuseTheOthers() {
        val reading = CountDownLatch(1)
        threads +=
            Thread {
                MediaSourceAccess(context, providerDeadlineMs = DEADLINE_MS).use { sources ->
                    sources.withProviderDeadline { _, stream ->
                        stream.set(AutoCloseable {})
                        reading.countDown()
                        provider.release.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    }
                }
            }.apply { start() }
        assertTrue(reading.await(WAIT_MS, TimeUnit.MILLISECONDS))

        assertEquals("first", read("first"))
        finishSilentReads()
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

    /** Reads a photo of [name] with a short deadline and returns its bytes as text. */
    private fun read(name: String): String? =
        MediaSourceAccess(context, providerDeadlineMs = DEADLINE_MS).use { sources ->
            sources.withUriInput(resolver, Uri.parse("content://$AUTHORITY/$name")) { input ->
                ParcelFileDescriptor.AutoCloseInputStream(input).use { it.readBytes().decodeToString() }
            }
        }

    /** Starts reading a photo that never finishes and waits until the provider has the call. */
    private fun startSilentRead() {
        val calls = provider.opened.size
        threads += Thread { results += runCatching { read("silent") }.getOrNull() }.apply { start() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (provider.opened.size == calls && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals("the provider has the call", calls + 1, provider.opened.size)
    }

    /** Lets the provider answer at last and waits for the abandoned reads to end. */
    private fun finishSilentReads() {
        assertTrue("the silent reads are still out", threads.all { it.isAlive })
        provider.release.countDown()
        threads.forEach { it.join(WAIT_MS) }
        assertTrue(threads.none { it.isAlive })
    }

    /** Serves a photo's name as its content, except for the photo it never opens. */
    class SilentProvider : ContentProvider() {
        val opened = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)

        /** Blocks inside the open of "silent" until [release]. */
        override fun openFile(
            uri: Uri,
            mode: String,
        ): ParcelFileDescriptor {
            val name = checkNotNull(uri.lastPathSegment)
            opened += name
            if (name == "silent") release.await(WAIT_MS, TimeUnit.MILLISECONDS)
            val file = File.createTempFile("photo", ".jpg", checkNotNull(context).cacheDir).apply { writeText(name) }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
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
