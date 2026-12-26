package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Android reports a speech engine's start on the main thread. These tests report it there, as Android does, and check
 * that engine setup and shutdown stay off that thread and that each attempt shuts its engine down exactly once (#6386).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsEngineResolverThreadingTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Cancels any resolution a failed test left running. */
    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Engine and voice reads run off the main thread although Android reports the engine's start on it. */
    @Test
    fun setupAfterAStartReportedOnTheMainThreadRunsOffIt() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val resolver = TtsEngineResolver(context, ttsFactory = factory, engineCatalog = RecordingCatalog(calls))

        val resolution = scope.async { resolveTtsOnDispatcher { resolver.resolve() } }
        factory.reportStartOnMainThread(0, TextToSpeech.SUCCESS)
        val result = awaitResult(resolution)

        assertTrue(result.hasUsableEngine)
        assertEquals(listOf("onInit"), calls.onMainThread())
        assertTrue("setup read nothing: ${calls.all()}", calls.all().containsAll(SETUP_CALLS))
        result.handle?.release()
    }

    /** A start Android reports as failed shuts the engine down once, off the main thread that reported it. */
    @Test
    fun failedStartShutsTheEngineDownOnceOffTheMainThread() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val resolver = TtsEngineResolver(context, ttsFactory = factory, engineCatalog = RecordingCatalog(calls))

        val resolution = scope.async { resolveTtsOnDispatcher { resolver.resolve() } }
        factory.reportStartOnMainThread(0, TextToSpeech.ERROR)
        val result = awaitResult(resolution)

        assertFalse(result.hasUsableEngine)
        val engine = factory.engine(0)
        assertTrue("engine never shut down", engine.awaitShutdowns(1))
        assertEquals(1, engine.shutdownCount)
        assertEquals(listOf("onInit"), calls.onMainThread())
    }

    /** Cancelling from the main thread while the engine starts shuts it down once, off the main thread. */
    @Test
    fun cancellingFromTheMainThreadShutsTheEngineDownOnceOffIt() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val resolver = TtsEngineResolver(context, ttsFactory = factory, engineCatalog = RecordingCatalog(calls))

        val resolution = scope.async { resolveTtsOnDispatcher { resolver.resolve() } }
        val engine = factory.awaitEngine(0)
        resolution.cancel()

        assertTrue("engine never shut down", engine.awaitShutdowns(1))
        assertFalse("engine shut down twice", engine.awaitShutdowns(2, LATE_SHUTDOWN_WAIT_MS))
        assertEquals(emptyList<String>(), calls.onMainThread())
    }

    /**
     * Setup that blocks inside the engine past the deadline yields an unusable result, shuts the engine down exactly
     * once, even after the blocked read returns, and does not hold up the next attempt.
     */
    @Test
    fun timedOutSetupShutsItsEngineDownOnceAndFreesTheNextAttempt() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val unblock = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val catalog = RecordingCatalog(calls, blockFirstRead = unblock, resumedAfterBlock = resumed)
        val resolver =
            TtsEngineResolver(
                context,
                ttsFactory = factory,
                engineCatalog = catalog,
                initTimeoutMs = SETUP_DEADLINE_MS,
            )

        val first = scope.async { resolveTtsOnDispatcher { resolver.resolve() } }
        factory.reportStartOnWorkerThread(0, TextToSpeech.SUCCESS)
        val timedOut = awaitResult(first)

        val second = scope.async { resolveTtsOnDispatcher { resolver.resolve() } }
        factory.reportStartOnWorkerThread(1, TextToSpeech.SUCCESS)
        val retried = awaitResult(second)

        assertFalse(timedOut.hasUsableEngine)
        assertNull(timedOut.handle)
        assertTrue("the next attempt waited for the blocked one", retried.hasUsableEngine)
        val stuck = factory.engine(0)
        assertTrue("timed-out engine never shut down", stuck.awaitShutdowns(1))

        unblock.countDown()
        assertTrue("blocked read never returned", resumed.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("timed-out engine shut down twice", stuck.awaitShutdowns(2, LATE_SHUTDOWN_WAIT_MS))
        assertEquals(1, stuck.shutdownCount)
        assertEquals(0, factory.engine(1).shutdownCount)
        retried.handle?.release()
    }

    /** Waits for [resolution] without blocking anything it needs: Android reported the start already. */
    private fun awaitResult(resolution: Deferred<TtsResolutionResult>): TtsResolutionResult =
        runBlocking { withTimeout(WAIT_MS) { resolution.await() } }

    /** Records which calls ran on the main thread. */
    private class CallLog {
        private val calls = CopyOnWriteArrayList<Pair<String, Boolean>>()

        /** Records [name] with whether the current thread is the main thread. */
        fun record(name: String) {
            calls += name to (Looper.myLooper() == Looper.getMainLooper())
        }

        /** Names of every recorded call. */
        fun all(): List<String> = calls.map { it.first }

        /** Names of the calls that ran on the main thread. */
        fun onMainThread(): List<String> = calls.filter { it.second }.map { it.first }
    }

    /** Engine catalog that records its calls and can block the first default-engine read until released. */
    private class RecordingCatalog(
        private val calls: CallLog,
        private val blockFirstRead: CountDownLatch? = null,
        private val resumedAfterBlock: CountDownLatch? = null,
    ) : TtsEngineCatalog {
        private val reads = AtomicInteger()

        /** Lists the one fixture engine. */
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> {
            calls.record("installedEngines")
            return listOf(
                TextToSpeech.EngineInfo().apply {
                    name = ENGINE
                    label = "Fixture"
                },
            )
        }

        /** Names the fixture engine, blocking the first read when the test asks for a stuck engine. */
        override fun defaultEnginePackage(tts: TextToSpeech): String {
            calls.record("defaultEngine")
            if (reads.getAndIncrement() == 0 && blockFirstRead != null) {
                blockFirstRead.await(BLOCKED_READ_LIMIT_MS, TimeUnit.MILLISECONDS)
                resumedAfterBlock?.countDown()
            }
            return ENGINE
        }

        /** Reports the fixture engine as the connected one. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String {
            calls.record("connectedEngine")
            return ENGINE
        }
    }

    /** Factory that keeps each engine and its start listener so the test can report the start where it chooses. */
    private class RecordingTtsFactory(
        private val calls: CallLog,
    ) : TtsFactory {
        private val engines = Collections.synchronizedList(mutableListOf<RecordingTextToSpeech>())
        private val listeners = Collections.synchronizedList(mutableListOf<TextToSpeech.OnInitListener>())
        private val created = List(MAX_ENGINES) { CountDownLatch(1) }

        /** Creates a recording engine without reporting its start. */
        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech =
            RecordingTextToSpeech(context, calls).also {
                engines += it
                listeners += listener
                created[engines.lastIndex].countDown()
            }

        /** Waits until the engine at [index] exists and returns it. */
        fun awaitEngine(index: Int): RecordingTextToSpeech {
            assertTrue("engine $index was never created", created[index].await(WAIT_MS, TimeUnit.MILLISECONDS))
            return engines[index]
        }

        /** The engine created at [index]. */
        fun engine(index: Int): RecordingTextToSpeech = engines[index]

        /** Reports [status] for engine [index] on the main thread, as Android does, and runs it there. */
        fun reportStartOnMainThread(
            index: Int,
            status: Int,
        ) {
            awaitEngine(index)
            Handler(Looper.getMainLooper()).post {
                calls.record("onInit")
                listeners[index].onInit(status)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }

        /** Reports [status] for engine [index] from a worker thread, which a blocked setup cannot stall. */
        fun reportStartOnWorkerThread(
            index: Int,
            status: Int,
        ) {
            awaitEngine(index)
            thread(name = "tts-start-$index") { listeners[index].onInit(status) }
        }
    }

    /** Engine that records its voice calls and counts its shutdowns. */
    private class RecordingTextToSpeech(
        context: Context,
        private val calls: CallLog,
    ) : TextToSpeech(context, {}) {
        private val shutdowns = AtomicInteger()
        private val shutdownLatches = List(2) { CountDownLatch(it + 1) }
        private var current: Voice? = null

        /** How many times the engine was shut down. */
        val shutdownCount: Int get() = shutdowns.get()

        /** Waits up to [timeoutMs] for the [count]th shutdown and reports whether it happened. */
        fun awaitShutdowns(
            count: Int,
            timeoutMs: Long = WAIT_MS,
        ): Boolean = shutdownLatches[count - 1].await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Records the audio attributes call. */
        override fun setAudioAttributes(attributes: AudioAttributes?): Int {
            calls.record("setAudioAttributes")
            return SUCCESS
        }

        /** Lists one installed offline voice in the device language. */
        override fun getVoices(): MutableSet<Voice> {
            calls.record("getVoices")
            return mutableSetOf(Voice("fixture-voice", Locale.getDefault(), Voice.QUALITY_HIGH, 0, false, emptySet()))
        }

        /** Records the voice choice. */
        override fun setVoice(voice: Voice?): Int {
            calls.record("setVoice")
            current = voice
            return SUCCESS
        }

        /** Records the voice read. */
        override fun getVoice(): Voice? {
            calls.record("getVoice")
            return current
        }

        /** Counts the shutdown and records the thread it ran on. */
        override fun shutdown() {
            calls.record("shutdown")
            shutdowns.incrementAndGet()
            shutdownLatches.forEach(CountDownLatch::countDown)
            super.shutdown()
        }
    }

    private companion object {
        const val ENGINE = "com.example.tts"
        const val MAX_ENGINES = 2
        const val WAIT_MS = 5_000L
        const val SETUP_DEADLINE_MS = 2_000L
        const val BLOCKED_READ_LIMIT_MS = 10_000L
        const val LATE_SHUTDOWN_WAIT_MS = 500L
        val SETUP_CALLS =
            listOf(
                "defaultEngine",
                "installedEngines",
                "connectedEngine",
                "setAudioAttributes",
                "getVoices",
                "setVoice",
            )
    }
}
