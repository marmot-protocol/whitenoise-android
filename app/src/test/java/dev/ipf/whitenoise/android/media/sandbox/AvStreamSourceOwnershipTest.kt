package dev.ipf.whitenoise.android.media.sandbox

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference

/** Fixed production entrypoints, controlled SDK close faults and definitive false bindings; no native parsing. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, shadows = [BorrowedDescriptorStatShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AvStreamSourceOwnershipTest {
    @Test
    fun deletedLocalMediaUriPreservesFileNotFound() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("deleted-local-media-", ".mp4")
        assertTrue(file.delete())
        MediaSourceAccess(context).use { sources ->
            assertThrows(FileNotFoundException::class.java) {
                sources.withMediaUriInput(context.contentResolver, Uri.fromFile(file)) {
                    error("Missing media must not reach the decoder")
                }
            }
        }
    }

    @Test
    fun localMediaUriCanOpenWhileProviderAdmissionIsOccupied() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("local-media-", ".bin")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            file.writeBytes(byteArrayOf(42))
            MediaSourceAccess(context).use { provider ->
                MediaSourceAccess(context).use { playback ->
                    val providerRead =
                        FutureTask {
                            provider.withProviderDeadline { _, _ ->
                                entered.countDown()
                                release.await(5, TimeUnit.SECONDS)
                            }
                        }
                    val localRead =
                        FutureTask {
                            playback.withMediaUriInput(context.contentResolver, Uri.fromFile(file)) { it.statSize }
                        }
                    Thread(providerRead).start()
                    try {
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        Thread(localRead).start()
                        assertEquals(1L, localRead.get(2, TimeUnit.SECONDS))
                    } finally {
                        release.countDown()
                        localRead.cancel(true)
                        assertEquals(true, providerRead.get(2, TimeUnit.SECONDS))
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    /** Duplicated Descriptors Report Their Actual File Length Without Replacing Original Objects. */
    @Test
    fun duplicatedDescriptorsReportTheirActualFileLengthWithoutReplacingOriginalObjects() {
        for (length in listOf(7, 4097)) {
            val file = File.createTempFile("selected-stat-", ".bin")
            try {
                file.writeBytes(ByteArray(length))
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { original ->
                    ParcelFileDescriptor.dup(original.fileDescriptor).use { duplicate ->
                        assertNotSame(original, duplicate)
                        assertEquals(length.toLong(), original.statSize)
                        assertEquals(file.length(), duplicate.statSize)
                    }
                    assertTrue(original.fileDescriptor.valid())
                    assertEquals(file.length(), original.statSize)
                }
            } finally {
                file.delete()
            }
        }
    }

    /** Original File Close Retains Admission Until Ack And Holds On Failure. */
    @Test
    fun originalFileCloseRetainsAdmissionUntilAckAndHoldsOnFailure() {
        exercise(staged = false, fails = false)
        exercise(staged = false, fails = true)
    }

    /** Staged Writer Close Retains Admission Until Ack And Holds On Failure. */
    @Test
    fun stagedWriterCloseRetainsAdmissionUntilAckAndHoldsOnFailure() {
        exercise(staged = true, fails = false)
        exercise(staged = true, fails = true)
    }

    /** The test clock never advances, so the retry that a device would run cannot release the stream here. */
    @Test
    fun aSourceCleanupThatEndsLastStillReleasesTheStream() {
        val admissions = admissions()
        val finishCleanup = CountDownLatch(1)
        val owner = AtomicReference<IsolatedAvStream>()
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
                /** Keeps this fixture as the context that the stream stores. */
                override fun getApplicationContext(): Context = this
            }
        val provider =
            object : EmptyProvider() {
                /** Holds the cleanup thread, then fails the open. */
                override fun openAssetFile(
                    uri: Uri,
                    mode: String,
                ): AssetFileDescriptor {
                    val stream = checkNotNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
                    owner.set(stream)
                    // The source's own cleanup runs on this one thread, so it waits behind this task.
                    sourceTimer(stream).execute { finishCleanup.await(10, TimeUnit.SECONDS) }
                    throw FileNotFoundException("Synthetic missing source")
                }
            }
        val authority = "stream.source.late.cleanup"
        provider.attachInfo(
            context,
            android.content.pm
                .ProviderInfo()
                .apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val failure = AtomicReference<Throwable?>()
        val uri = Uri.parse("content://$authority/source")
        val call =
            launch(failure) { IsolatedAvStream.openUri(context, uri, false, true, 1, AvStreamLane.Analysis) }
        try {
            call.join(5000)
            assertTrue(failure.get()?.stackTraceToString(), failure.get() is FileNotFoundException)
            // Every release check that the failed open asked for has now run and found the cleanup unfinished.
            val checked = CountDownLatch(1)
            (field(owner.get(), "callbackHandler") as android.os.Handler).post { checked.countDown() }
            assertTrue(checked.await(5, TimeUnit.SECONDS))
            assertFalse(awaitRetired(owner.get(), 0))
            finishCleanup.countDown()
            assertTrue(awaitRetired(owner.get(), 5000))
        } finally {
            finishCleanup.countDown()
            call.join(5000)
            owner.get()?.let { stream ->
                if (admissions.current(AvStreamLane.Analysis, admissions.epoch()) === stream) {
                    admissions.release(AvStreamLane.Analysis, stream)
                }
            }
        }
    }

    /** Waits off the main thread, as the production check requires. */
    private fun awaitRetired(
        stream: IsolatedAvStream,
        timeoutMs: Long,
    ): Boolean {
        val wait = FutureTask { stream.awaitRetired(timeoutMs) }
        Thread(wait).start()
        return wait.get(10, TimeUnit.SECONDS)
    }

    /** The single thread that runs [stream]'s source cleanup. */
    private fun sourceTimer(stream: IsolatedAvStream): Executor {
        val sources = field(stream, "sources") as MediaSourceAccess
        val timer = MediaSourceAccess::class.java.getDeclaredField("sourceTimer").apply { isAccessible = true }
        return (timer.get(sources) as Lazy<*>).value as Executor
    }

    // Source acquisition, account retirement and synthetic capability teardown share one fixture.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun exercise(
        staged: Boolean,
        fails: Boolean,
    ) {
        val admissions = admissions()
        assertNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
        assertNull(admissions.current(AvStreamLane.Playback, admissions.epoch()))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nextSourceOpened = CountDownLatch(1)
        val actors = mutableSetOf<IsolatedAvStream>()
        val calls = mutableListOf<Thread>()
        val context =
            object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
                var binds = 0

                override fun getApplicationContext(): Context = this

                override fun unbindService(conn: ServiceConnection) = Unit

                override fun bindIsolatedService(
                    service: Intent,
                    flags: Int,
                    instanceName: String,
                    executor: Executor,
                    conn: ServiceConnection,
                ): Boolean {
                    binds++
                    val owner = checkNotNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
                    synchronized(actors) { actors += owner }
                    if (!staged && binds == 1) {
                        val resources = resources(owner)
                        val retained = field(owner, "input") as MediaParentResource<*>
                        val original =
                            held(resources)
                                .map { it.value }
                                .filterIsInstance<ParcelFileDescriptor>()
                                .single { it !== retained.value }
                        installCloser(resources) { value ->
                            if (value === original) holdClose(entered, release, fails)
                            value.close()
                        }
                    }
                    return false // No isolated process or parser ever receives this fixture's input.
                }
            }
        val file =
            File
                .createTempFile(
                    "stream-source-owner-",
                    ".bin",
                ).apply { writeBytes(ByteArray(12) { it.toByte() }) }
        val authority = "stream.source.${if (staged) "staged" else "original"}.${if (fails) "fail" else "block"}"
        var opens = 0
        val provider =
            object : EmptyProvider() {
                override fun openAssetFile(
                    uri: Uri,
                    mode: String,
                ): AssetFileDescriptor {
                    opens++
                    if (opens >= if (staged) 2 else 1) nextSourceOpened.countDown()
                    val owner = checkNotNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
                    synchronized(actors) { actors += owner }
                    if (staged && opens == 1) {
                        installCloser(resources(owner)) { value ->
                            if (value is FileOutputStream) holdClose(entered, release, fails)
                            value.close()
                        }
                    }
                    val input = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    return AssetFileDescriptor(input, if (staged) 1L else 0L, if (staged) 4L else file.length())
                }
            }
        provider.attachInfo(
            context,
            android.content.pm
                .ProviderInfo()
                .apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = Uri.parse("content://$authority/source")
        val firstFailure = AtomicReference<Throwable?>()
        try {
            // A held owner never releases on failure, so a later request is refused at once; the finally restores it.
            if (fails) AvStreamReserveTiming.deadlineMs = 0
            calls +=
                launch(firstFailure) {
                    if (staged) {
                        IsolatedAvStream.openUri(context, uri, false, true, 1, AvStreamLane.Analysis)
                    } else {
                        IsolatedAvStream.openFile(context, file, false, true, 1, AvStreamLane.Analysis)
                    }
                }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val firstOwner = checkNotNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
            val secondFailure = AtomicReference<Throwable?>()
            calls +=
                launch(secondFailure) { IsolatedAvStream.openUri(context, uri, false, true, 1, AvStreamLane.Analysis) }
            awaitParkedOrSettled(nextSourceOpened, calls[1])
            assertEquals("No next source may open before the original/staged close ACK", 1L, nextSourceOpened.count)
            release.countDown()
            calls.first().join(2000)
            assertFalse(calls.first().isAlive)
            assertTrue(firstFailure.get()?.stackTraceToString(), firstFailure.get() is IOException)
            if (fails) {
                // The held old owner refuses this second request before it can acquire any source descriptor.
                calls[1].join(2000)
                assertFalse(calls[1].isAlive)
                assertTrue(secondFailure.get()?.stackTraceToString(), secondFailure.get() is MediaAdmissionFailure)
                assertEquals(if (staged) 1 else 0, opens)
                IsolatedAvStream.retireActive()
                val replacementFailure = AtomicReference<Throwable?>()
                calls +=
                    launch(replacementFailure) {
                        IsolatedAvStream.openUri(context, uri, false, true, 1, AvStreamLane.Analysis)
                    }
                calls.last().join(2000)
                assertFalse(calls.last().isAlive)
                assertTrue(
                    replacementFailure.get()?.stackTraceToString(),
                    replacementFailure.get() is MediaAdmissionFailure,
                )
                assertEquals("Account reset cannot erase a failed descriptor close", 1L, nextSourceOpened.count)
                val owner = checkNotNull(admissions.current(AvStreamLane.Analysis, admissions.epoch()))
                assertFalse(resources(owner).available())
                assertEquals(if (staged) 1 else 0, opens)
            } else {
                // Caller return is not the retained owner's asynchronous cleanup ACK.
                val retired = AtomicReference<Boolean?>()
                val retirementFailure = AtomicReference<Throwable?>()
                val retirementWaiter =
                    Thread {
                        runCatching { firstOwner.awaitRetired() }
                            .onSuccess { retired.set(it) }
                            .onFailure { retirementFailure.set(it) }
                    }
                calls += retirementWaiter
                retirementWaiter.start()
                retirementWaiter.join(AvStreamProtocol.CALL_DEADLINE_MS + 2000)
                assertFalse(retirementWaiter.isAlive)
                assertNull(retirementFailure.get()?.stackTraceToString(), retirementFailure.get())
                assertEquals(true, retired.get())
                awaitSourceCall(nextSourceOpened, calls[1])
                assertTrue(secondFailure.get()?.stackTraceToString(), secondFailure.get() is IOException)
                assertEquals(if (staged) 2 else 1, opens)
            }
        } finally {
            AvStreamReserveTiming.deadlineMs = AvStreamProtocol.CALL_DEADLINE_MS
            release.countDown()
            calls.forEach {
                it.interrupt()
                it.join(2000)
            }
            // Simulate fixture-process exit only after hold assertions; never reset the failed production ledger.
            synchronized(actors) { actors.toList() }.forEach { owner ->
                val resources = resources(owner)
                installCloser(resources) { it.close() }
                held(resources).forEach { runCatching { it.value.close() } }
                owner.close()
                (field(owner, "callbacks") as android.os.HandlerThread).quitSafely()
                (field(owner, "rpc") as java.util.concurrent.ExecutorService).shutdown()
                (field(owner, "retirement") as java.util.concurrent.ExecutorService).shutdown()
                if (admissions.current(AvStreamLane.Analysis, admissions.epoch()) ===
                    owner
                ) {
                    admissions.release(AvStreamLane.Analysis, owner)
                }
            }
            file.delete()
        }
    }

    private fun awaitSourceCall(
        opened: CountDownLatch,
        call: Thread,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(AvStreamProtocol.CALL_DEADLINE_MS)
        assertTrue(opened.await(AvStreamProtocol.CALL_DEADLINE_MS, TimeUnit.MILLISECONDS))
        val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
        if (remaining > 0) TimeUnit.NANOSECONDS.timedJoin(call, remaining)
        assertFalse(call.isAlive)
    }

    /** Returns once [call] has opened a source, parked on lane admission or finished; nothing waits on a timer. */
    private fun awaitParkedOrSettled(
        opened: CountDownLatch,
        call: Thread,
    ) {
        val waiters = field(null, "reserveWaiters") as AtomicIntegerArray
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (opened.count > 0 && waiters.get(AvStreamLane.Analysis.ordinal) == 0 && call.isAlive) {
            check(System.nanoTime() < deadline) { "The next source call neither parked nor settled" }
            Thread.yield()
        }
    }

    private fun holdClose(
        entered: CountDownLatch,
        release: CountDownLatch,
        fails: Boolean,
    ) {
        entered.countDown()
        check(release.await(10, TimeUnit.SECONDS))
        if (fails) throw IOException("Synthetic descriptor close failure")
    }

    @Suppress("TooGenericExceptionCaught") // Capture exact controlled startup failures on the fixture thread.
    private fun launch(failure: AtomicReference<Throwable?>, open: () -> IsolatedAvStream): Thread =
        Thread {
            try {
                open().close()
                failure.set(AssertionError("The definitive false binding must not return a stream"))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }.apply { start() }

    @Suppress("UNCHECKED_CAST")
    private fun admissions(): AvStreamAdmissions<IsolatedAvStream> {
        val current = field(null, "admissions") as AvStreamAdmissions<IsolatedAvStream>
        return current
    }

    private fun resources(owner: IsolatedAvStream): MediaParentResources {
        val current = field(owner, "parentResources") as MediaParentResources
        return current
    }

    @Suppress("UNCHECKED_CAST")
    private fun held(resources: MediaParentResources): List<MediaParentResource<*>> =
        synchronized(resources) {
            MediaParentResources::class.java
                .getDeclaredField("held")
                .apply { isAccessible = true }
                .get(resources)
                .let { (it as Set<MediaParentResource<*>>).toList() }
        }

    private fun installCloser(
        resources: MediaParentResources,
        closer: (AutoCloseable) -> Unit,
    ) {
        MediaParentResources::class.java
            .getDeclaredField("closer")
            .apply { isAccessible = true }
            .set(resources, closer)
    }

    /**
     * Reads a private fixture field so assertions can inspect the exact owner rather than a replacement
     * instance.
     */
    private fun field(
        owner: IsolatedAvStream?,
        name: String,
    ): Any? =
        IsolatedAvStream::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner)

    private abstract class EmptyProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String = "video/mp4"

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
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }
}
