package dev.ipf.whitenoise.android.media.sandbox

import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A still image the app holds as a file, decoded through the real transport and pool (#4848). The file reaches its
 * domain's worker as a read-only descriptor opened only once the request holds that worker, and a file whose decode
 * failed is quarantined by its content, as bytes are.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class)
class MediaFileDecodeTest {
    @get:Rule val folder = TemporaryFolder()

    private val plainDecodes = Collections.synchronizedList(mutableListOf<Boolean>())

    /**
     * Runs one complete decode on the test thread first, so Robolectric's native runtime loads there rather than on
     * several decode threads at once, as in [MediaWorkerDomainTest].
     */
    @Before
    fun loadNativeRuntimeOnTheTestThread() {
        val context = fixture(validReplyAt = { true })
        val transport = lane(context)
        try {
            val bytes = byteArrayOf(1)
            MediaTrustScope.within(A) { transport.decode(bytes, 1, false, MediaDecodePolicy.DECODE) }?.recycle()
        } finally {
            context.dieAll()
            transport.close()
            plainDecodes.clear()
        }
    }

    /** Each file reaches its own domain's worker whole, as a plain unoriented decode. */
    @Test
    fun aFileReachesItsDomainWorkerUnoriented() {
        val context = fixture(validReplyAt = { true })
        val transport = lane(context)
        try {
            val files = listOf(file("a", 3), file("b", 5), file("c", 7))
            for ((file, domain) in files.zip(listOf(A, B, A))) {
                assertNotNull("the worker's pixels come back", decodeIn(transport, file, domain))
            }
            val (first, second) = context.bindings.map { it.remote }
            assertEquals("domain A's worker took both of A's files", listOf(3, 7), first.inputs.toList())
            assertEquals("domain B's worker took only B's", listOf(5), second.inputs.toList())
            assertEquals("every input is a plain unoriented decode", listOf(true, true, true), plainDecodes.toList())
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /** An empty, missing or over-limit file is refused before any worker starts. */
    @Test
    fun filesOutsideTheInputBoundsStartNoWorker() {
        val context = fixture(validReplyAt = { true })
        val transport = lane(context)
        try {
            val oversized =
                folder.newFile("oversized").also {
                    RandomAccessFile(it, "rw").use { raf -> raf.setLength(MediaDecodePolicy.MAX_INPUT_BYTES + 1L) }
                }
            val sources = listOf(folder.newFile("empty"), File(folder.root, "missing"), oversized)
            for (source in sources) assertNull(source.name, decodeIn(transport, source, A))
            assertEquals("no worker was started", 0, context.bindings.size)
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /** A file whose decode failed is refused, under a new name too, without contacting a worker. */
    @Test
    fun aFailedFileIsQuarantinedByItsContent() {
        val context = fixture(validReplyAt = { it != 0 })
        val transport = lane(context)
        try {
            val first = file("lease-1", 4)
            assertNull(decodeIn(transport, first, A))
            val failed = context.bindings.single().remote
            assertTrue(failed.retired.await(2, TimeUnit.SECONDS))
            failed.die()
            val again = first.copyTo(File(folder.root, "lease-2"))
            assertNull("the same content is still quarantined", decodeIn(transport, again, A))
            assertEquals("a quarantined file starts no worker", 1, context.bindings.size)
            val other = file("other", 4)
            assertFalse("same length, other content", first.readBytes().contentEquals(other.readBytes()))
            assertNotNull("other content of the same length still decodes", decodeIn(transport, other, A))
        } finally {
            context.dieAll()
            transport.close()
        }
    }

    /**
     * A file request waiting for a worker holds no descriptor for it: a file removed while it waits never reaches a
     * worker once one frees up.
     */
    @Test
    fun aWaitingFileRequestOpensItsFileOnlyOnceItHoldsAWorker() {
        val context = fixture(reply = false)
        val transport = lane(context)
        val held = listOf(A, B, C).mapIndexed { index, domain -> startDecode(transport, index + 1, domain, true) }
        val waiting = file("waiting", WAITING_LENGTH)
        val result = AtomicReference<Any?>(Unit)
        val caller = Thread { result.set(decodeHere(transport, waiting, D)) }
        try {
            repeat(MediaWorkerPool.MAX_LIVE_GENERATIONS) {
                val worker = context.next().remote
                assertTrue(worker.decoded.await(2, TimeUnit.SECONDS))
            }
            caller.start()
            awaitTimedWait(caller)
            assertTrue(waiting.delete())
            context.bindings.forEach { bound ->
                assertTrue(withWorkerIdentity { bound.remote.deliverHeldReply(successfulPixelReply()) })
            }
            held.forEach(DecodeCall::join)
            context.dieAll()
            caller.join(TimeUnit.SECONDS.toMillis(JOIN_SECONDS))
            assertNull("the removed file decodes nothing", result.get())
            val inputs = synchronized(context.bindings) { context.bindings.flatMap { it.remote.inputs.toList() } }
            assertTrue("no worker received the removed file: $inputs", WAITING_LENGTH !in inputs)
        } finally {
            held.forEach(DecodeCall::interruptAndJoin)
            caller.interrupt()
            context.dieAll()
            transport.close()
        }
    }

    /** A binding fixture whose workers record what each decode request lent them. */
    private fun fixture(
        reply: Boolean = true,
        validReplyAt: (Int) -> Boolean = { false },
    ) = BindingFixture(
        ApplicationProvider.getApplicationContext(),
        reply = reply,
        validReplyAt = validReplyAt,
        onDecode = ::record,
    )

    /** Records whether each request a worker received is a plain, unoriented decode. */
    private fun record(payload: Bundle) {
        plainDecodes += payload.getInt("operation") == MediaDecodePolicy.DECODE && !payload.getBoolean("oriented")
    }

    /**
     * An account reset that replaces and reactivates the transport's session while a file is still being read refuses
     * that file's request: it reaches no worker of the new session, so one account's plaintext never crosses a reset.
     */
    @Test
    fun aFileReadAcrossAnAccountResetReachesNoWorker() {
        val context = fixture(validReplyAt = { true })
        val transport = lane(context)
        val reading = CountDownLatch(1)
        val resetDone = CountDownLatch(1)
        MediaFileSource.beforeDigestForTest = {
            reading.countDown()
            resetDone.await(JOIN_SECONDS, TimeUnit.SECONDS)
        }
        try {
            val result = AtomicReference<Any?>(Unit)
            val caller = Thread { result.set(decodeHere(transport, file("old-account", 8), A)) }
            caller.start()
            assertTrue("the file is being read", reading.await(JOIN_SECONDS, TimeUnit.SECONDS))
            // What resetting the decoder for an account switch does to the image lane's retained transport.
            transport.invalidateSession()
            transport.activateSession()
            resetDone.countDown()
            caller.join(TimeUnit.SECONDS.toMillis(JOIN_SECONDS))
            assertNull("the old request decodes nothing", result.get())
            assertEquals("the old request starts no worker", 0, context.bindings.size)
        } finally {
            MediaFileSource.beforeDigestForTest = null
            resetDone.countDown()
            context.dieAll()
            transport.close()
        }
    }

    /** A domain lane without spares, so every binding is one domain's own generation. */
    private fun lane(context: BindingFixture) =
        IsolatedMediaTransport(
            context,
            "images",
            spares = 0,
            deadlineMs = RECOVERY_DEADLINE_MS,
            liveLimit = MediaWorkerPool.MAX_LIVE_GENERATIONS,
        )

    /** A file of [length] bytes whose content is unique to [name]. */
    private fun file(
        name: String,
        length: Int,
    ): File {
        val content = ByteArray(length) { (it + name.hashCode()).toByte() }
        return folder.newFile(name).apply { writeBytes(content) }
    }

    /** Decodes [file] in [domain] on a caller thread of its own, as the other transport tests do, and waits for it. */
    private fun decodeIn(
        transport: IsolatedMediaTransport,
        file: File,
        domain: MediaTrustDomain,
    ): android.graphics.Bitmap? {
        val result = AtomicReference<android.graphics.Bitmap?>()
        val caller = Thread { result.set(decodeHere(transport, file, domain)) }
        caller.start()
        caller.join(TimeUnit.SECONDS.toMillis(JOIN_SECONDS))
        assertFalse("the decode must finish", caller.isAlive)
        return result.get()
    }

    /** Decodes [file] in [domain] on this thread with a decoder bound on entry, mapping a failure to null. */
    private fun decodeHere(
        transport: IsolatedMediaTransport,
        file: File,
        domain: MediaTrustDomain,
    ): android.graphics.Bitmap? =
        try {
            MediaTrustScope.within(domain) { transport.fileDecoder()?.decode(file, 1) }
        } catch (_: IOException) {
            null
        }

    /** The file is lent read-only and whole, so a worker can read the app's copy but never change it. */
    @Test
    fun aFileIsLentReadOnlyWithItsWholeContent() {
        val file = file("lent", LENT_LENGTH)
        val source = checkNotNull(MediaFileSource.of(file))
        MediaSourceAccess(ApplicationProvider.getApplicationContext()).use { sources ->
            val lent =
                source.withInput(sources) { input ->
                    val content = FileInputStream(input.fileDescriptor).readBytes()
                    val writable =
                        try {
                            FileOutputStream(input.fileDescriptor).write(0)
                            true
                        } catch (_: IOException) {
                            false
                        }
                    content to writable
                }
            assertArrayEquals(file.readBytes(), checkNotNull(lent).first)
            assertFalse("the lent descriptor cannot write", lent.second)
        }
        val original = ByteArray(LENT_LENGTH) { (it + "lent".hashCode()).toByte() }
        assertArrayEquals("the app's copy is unchanged", original, file.readBytes())
    }

    private companion object {
        val A = MediaTrustDomain.Conversation("account", "a")
        val B = MediaTrustDomain.Conversation("account", "b")
        val C = MediaTrustDomain.Conversation("account", "c")
        val D = MediaTrustDomain.Conversation("account", "d")
        const val WAITING_LENGTH = 9
        const val LENT_LENGTH = 11
        const val JOIN_SECONDS = 10L
        const val RECOVERY_DEADLINE_MS = 3_000L
    }
}
