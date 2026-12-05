package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Real isolated processes, selected media descriptors and kernel retirement on the same build. */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
@MediaContainmentAcceptance
class AutomaticAvPairDeviceTest {
    /** Two distinct posters and waveforms share one worker each without swapping their outputs. */
    @Test
    @MediaAvTraceCase
    fun sameDomainPostersAndWaveformsUseFewerFullyRetiredWorkers() {
        val domain = received("test-account", "test-chat", 'a')
        assertEquals(1, testPosters(domain, domain).size)
        val recording = checkNotNull(AutomaticAvDomain.voiceReview("test-account", "test-chat"))
        withInputs("tone-aac.m4a", "tone-pcm.wav") { first, second ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            IsolatedAutomaticAvTransport(context).use { reference ->
                val firstExpected = checkNotNull(reference.waveform(first))
                val secondExpected = checkNotNull(reference.waveform(second))
                check(!firstExpected.contentEquals(secondExpected))
                val workers =
                    runWithQueuedFiles(
                        first,
                        { decoder -> assertArrayEquals(firstExpected, decoder.waveform(first, recording), 0f) },
                        { decoder -> assertArrayEquals(secondExpected, decoder.waveform(second, recording), 0f) },
                    )
                assertEquals(listOf(0), workers)
            }
        }
    }

    /** Chat, account, sender and unclassified inputs each get a separate worker. */
    @Test
    @MediaAvTraceCase
    fun unrelatedFilesNeverShareAnAutomaticWorker() {
        val first = received("test-account", "first-chat", 'a')
        val separate = listOf(0, 1)
        assertEquals(separate, testPosters(first, received("test-account", "second-chat", 'a')))
        assertEquals(separate, testPosters(first, received("other-account", "first-chat", 'a')))
        assertEquals(separate, testPosters(first, received("test-account", "first-chat", 'b')))
        assertEquals(separate, testPosters(null, null))
    }

    /**
     * An unclassified probe that arrived between two matching files is served in its turn. Pairing the files
     * around it would make it wait for both decodes, which can outlast its admission budget.
     */
    @Test
    fun anOrdinaryProbeBetweenTwoMatchingFilesIsServedInItsTurn() {
        val domain = received("test-account", "test-chat", 'a')
        val workers =
            withInputs("red-h264.mp4", "blue-h264.mp4") { red, blue ->
                runWithQueuedFiles(
                    red,
                    { decoder -> verifyPoster(decoder, red, domain, red = true) },
                    { decoder -> verifyPoster(decoder, blue, null, red = false) },
                    { decoder -> verifyPoster(decoder, blue, domain, red = false) },
                )
            }
        assertEquals(listOf(0, 1, 2), workers)
    }

    /** Stage two visibly different posters so a swapped input, slot or reply fails. */
    private fun testPosters(
        firstDomain: AutomaticAvDomain?,
        secondDomain: AutomaticAvDomain?,
    ): List<Int> =
        withInputs("red-h264.mp4", "blue-h264.mp4") { first, second ->
            runWithQueuedFiles(
                first,
                { decoder -> verifyPoster(decoder, first, firstDomain, red = true) },
                { decoder -> verifyPoster(decoder, second, secondDomain, red = false) },
            )
        }

    /**
     * Keeps the lane occupied until every caller has joined the line, one after the other, then lets them
     * through. Returns, for each worker started after the blocker's, the position of the caller that started it.
     */
    private fun runWithQueuedFiles(
        blockerSource: File,
        vararg operations: (IsolatedAutomaticAvTransport) -> Unit,
    ): List<Int> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val witnesses = CopyOnWriteArrayList<Pair<KernelProcessWitness, Thread>>()
        val occupied = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(operations.size + 1)
        try {
            IsolatedAutomaticAvTransport(context, processWitnessFactory = {
                KernelProcessWitness().also {
                    witnesses.add(it to Thread.currentThread())
                    if (witnesses.size == 1) {
                        occupied.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
            }).use { decoder ->
                val blocker = executor.submit { checkNotNull(decoder.probe(blockerSource, 16, false)) }
                check(occupied.await(5, TimeUnit.SECONDS))
                val requests = operations.map { operation -> queueBehindBlocker(executor, decoder, operation) }
                val started = SystemClock.elapsedRealtime()
                release.countDown()
                blocker.get(10, TimeUnit.SECONDS)
                requests.forEach { it.second.get(15, TimeUnit.SECONDS) }
                check(witnesses.all { it.first.confirmedGone() })
                val owners = witnesses.drop(1).map { worker -> requests.indexOfFirst { it.first === worker.second } }
                val elapsed = SystemClock.elapsedRealtime() - started
                android.util.Log.i("AutomaticAvPair", "files=${operations.size} workers=${owners.size} ms=$elapsed")
                return owners
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
            check(executor.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    /** Starts one caller and returns once it is waiting in line, so the next caller arrives after it. */
    private fun queueBehindBlocker(
        executor: ExecutorService,
        decoder: IsolatedAutomaticAvTransport,
        operation: (IsolatedAutomaticAvTransport) -> Unit,
    ): Pair<Thread, Future<*>> {
        val owner = AtomicReference<Thread>()
        val result =
            executor.submit {
                owner.set(Thread.currentThread())
                operation(decoder)
            }
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (owner.get()?.state != Thread.State.TIMED_WAITING) {
            check(SystemClock.elapsedRealtime() < deadline) { "Every request must reach the occupied lane" }
            SystemClock.sleep(5)
        }
        return owner.get() to result
    }

    /** Isolate file ownership from the APK assets and remove only these test-owned files. */
    private fun <T> withInputs(
        first: String,
        second: String,
        check: (File, File) -> T,
    ): T {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val folder =
            java.nio.file.Files
                .createTempDirectory(instrumentation.targetContext.cacheDir.toPath(), "av-pair")
        try {
            val files =
                listOf(first, second).map { name ->
                    folder.resolve(name).toFile().also { file ->
                        instrumentation.context.assets.open("native-av-corpus/$name").use { input ->
                            file.outputStream().use { input.copyTo(it) }
                        }
                    }
                }
            return check(files[0], files[1])
        } finally {
            kotlin.check(folder.toFile().deleteRecursively())
        }
    }

    /** Validate that the poster was copied from the expected selected file. */
    private fun verifyPoster(
        decoder: IsolatedAutomaticAvTransport,
        source: File,
        domain: AutomaticAvDomain?,
        red: Boolean,
    ) {
        val poster = checkNotNull(decoder.probe(source, 64, true, domain)?.poster)
        try {
            val pixel = poster.getPixel(poster.width / 2, poster.height / 2)
            assertTrue(if (red) Color.red(pixel) > 200 else Color.blue(pixel) > 200)
        } finally {
            poster.recycle()
        }
    }

    /** Create a domain from a deterministic dummy sender and local test account. */
    private fun received(
        account: String,
        chat: String,
        sender: Char,
    ): AutomaticAvDomain {
        val scope = MediaTrustDomain.Conversation(account, chat)
        return checkNotNull(AutomaticAvDomain.received(scope, sender.toString().repeat(64)))
    }
}
