package dev.ipf.whitenoise.android.media

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.media.AnimationSourceFixtures.gif
import dev.ipf.whitenoise.android.media.sandbox.MediaSourceAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies composer preview classification routes through the process-wide MediaSourceAccess provider
 * admission gate, cancels cleanly without late publication, and releases admission before decoder IPC.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class LocalPreviewSourceProviderAdmissionTest {
    /**
     * Simultaneous shelf and full-preview requests admit only one provider operation, cancel queued work
     * without late publication, release provider admission before decoder IPC, and allow later admission.
     */
    @Test
    fun simultaneousPreviewRequestsSerializeAdmissionReleaseBeforeDecodeAndHonorCancellation() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val gifFile = createTempGif(context, "preview-admit-")
            val uri = Uri.parse("content://controlled.preview.provider/item-1")
            val firstEntered = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val tracker = ConcurrencyTracker()
            val publishedQueued = AtomicBoolean(false)
            val admissionFreeDuringDecode = AtomicBoolean(false)

            val shelfJob =
                async(Dispatchers.IO) {
                    val source =
                        readLocalPreviewSource(context, uri, currentCoroutineContext()[Job]) { _, _, _, block ->
                            tracker.track {
                                firstEntered.countDown()
                                check(releaseFirst.await(2, TimeUnit.SECONDS))
                                openGifDescriptor(gifFile).use(block)
                            }
                        }
                    decodeLocalPreviewAnimation(source) { bytes ->
                        MediaSourceAccess(context).use { probe ->
                            admissionFreeDuringDecode.set(probe.withProviderDeadline { _, _ -> true } == true)
                        }
                        bytes.size
                    }
                }

            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            val fullPreviewJob =
                launch(Dispatchers.Default) {
                    withContext(Dispatchers.IO) {
                        val source =
                            readLocalPreviewSource(context, uri, currentCoroutineContext()[Job]) { _, _, _, block ->
                                tracker.track { openGifDescriptor(gifFile).use(block) }
                            }
                        decodeLocalPreviewStill(source) { publishedQueued.set(true) }
                    }
                }

            delay(50)
            assertEquals(1, tracker.openCount.get())
            assertEquals(1, tracker.maxConcurrent.get())
            fullPreviewJob.cancelAndJoin()
            releaseFirst.countDown()

            assertTrue(checkNotNull(shelfJob.await()) > 0)
            assertEquals(1, tracker.openCount.get())
            assertEquals(1, tracker.maxConcurrent.get())
            assertTrue(admissionFreeDuringDecode.get())
            assertFalse(publishedQueued.get())
        }

    /**
     * Cancelling a blocking provider read inside withContext signals the provider immediately while the
     * call is still in flight, retains provider admission until the read unwinds or its deadline passes,
     * suppresses late publication, and frees admission for subsequent reads.
     */
    @Test
    fun activePreviewCancellationSignalsProviderSuppressesLatePublicationAndFreesAdmission() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val gifFile = createTempGif(context, "preview-cancel-")
            val uri = Uri.parse("content://controlled.preview.provider/item-2")
            val entered = CountDownLatch(1)
            val signalCanceled = CountDownLatch(1)
            val allowUnwind = CountDownLatch(1)
            val latePublished = AtomicBoolean(false)
            val cancelledOutcome = AtomicBoolean(false)

            val activeJob =
                launch(Dispatchers.Default) {
                    try {
                        withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()[Job]
                            val source =
                                readLocalPreviewSource(context, uri, job) { _, _, signal, block ->
                                    signal.setOnCancelListener { signalCanceled.countDown() }
                                    entered.countDown()
                                    awaitUninterruptibly(allowUnwind)
                                    openGifDescriptor(gifFile).use(block)
                                }
                            decodeLocalPreviewAnimation(source) { latePublished.set(true) }
                        }
                    } catch (_: CancellationException) {
                        cancelledOutcome.set(true)
                    }
                }

            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                activeJob.cancel()
                assertTrue(signalCanceled.await(1, TimeUnit.SECONDS))
                assertFalse(activeJob.isActive)
                assertFalse(activeJob.isCompleted)

                val probeEntered = CountDownLatch(1)
                val probeThread = startProviderProbe(context, probeEntered)
                assertFalse(probeEntered.await(100, TimeUnit.MILLISECONDS))

                allowUnwind.countDown()
                activeJob.join()
                probeThread.join(2_000)
                assertTrue(probeEntered.count == 0L)
                assertTrue(cancelledOutcome.get())
                assertFalse(latePublished.get())
            } finally {
                allowUnwind.countDown()
                activeJob.cancel()
            }

            val followUp =
                readLocalPreviewSource(context, uri, currentCoroutineContext()[Job]) { _, _, _, block ->
                    openGifDescriptor(gifFile).use(block)
                }
            assertTrue(followUp is LocalPreviewSource.Animation)
        }

    /** Preview reads share the exact process-wide MediaSourceAccess provider admission gate. */
    @Test
    fun previewReadWaitsBehindMediaSourceAccessProviderAdmission() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gifFile = createTempGif(context, "preview-shared-gate-")
        val uri = Uri.parse("content://controlled.preview.provider/item-3")
        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val previewEntered = CountDownLatch(1)
        val holder =
            Thread {
                MediaSourceAccess(context).use { sources ->
                    sources.withProviderDeadline { _, _ ->
                        holderEntered.countDown()
                        check(releaseHolder.await(2, TimeUnit.SECONDS))
                        true
                    }
                }
            }
        holder.start()
        try {
            assertTrue(holderEntered.await(2, TimeUnit.SECONDS))
            var result: LocalPreviewSource? = null
            val previewThread =
                Thread {
                    result =
                        readLocalPreviewSource(context, uri) { _, _, _, block ->
                            previewEntered.countDown()
                            openGifDescriptor(gifFile).use(block)
                        }
                }
            previewThread.start()
            assertFalse(previewEntered.await(100, TimeUnit.MILLISECONDS))
            releaseHolder.countDown()
            previewThread.join(2_000)
            assertFalse(previewThread.isAlive)
            assertTrue(previewEntered.count == 0L)
            assertTrue(result is LocalPreviewSource.Animation)
        } finally {
            releaseHolder.countDown()
            holder.join(2_000)
        }
    }

    /** Both composer preview surfaces route classification through the shared admission-gated helper. */
    @Test
    fun composerPreviewSurfacesDoNotBypassProviderAdmissionGate() {
        val shelf =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/ComposerAttachmentShelf.kt")
        val preview =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaPreview.kt")
        assertFalse("openInputStream(" in shelf)
        assertFalse("openInputStream(" in preview)
        assertTrue("readLocalPreviewSource(context, uri," in shelf)
        assertTrue("readLocalPreviewSource(context, uri," in preview)
    }

    private fun createTempGif(
        context: Context,
        prefix: String,
    ): File =
        File.createTempFile(prefix, ".gif", context.cacheDir).apply {
            writeBytes(gif())
            deleteOnExit()
        }

    private fun startProviderProbe(
        context: Context,
        entered: CountDownLatch,
    ): Thread =
        Thread {
            MediaSourceAccess(context).use { probe ->
                probe.withProviderDeadline { _, _ ->
                    entered.countDown()
                    true
                }
            }
        }.apply { start() }

    private fun awaitUninterruptibly(latch: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (latch.count > 0L && System.nanoTime() < deadline) {
            try {
                latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                // Simulate a provider call that ignores thread interruption until its own unwind completes.
            }
        }
    }

    private class ConcurrencyTracker {
        private val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val openCount = AtomicInteger(0)

        fun <T> track(block: () -> T): T {
            openCount.incrementAndGet()
            maxConcurrent.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            return try {
                block()
            } finally {
                inFlight.decrementAndGet()
            }
        }
    }

    private fun openGifDescriptor(file: File): AssetFileDescriptor =
        AssetFileDescriptor(
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
            0L,
            file.length(),
        )
}
