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
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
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

        val resolution = resolver.startResolving()
        factory.reportStartOnMainThread(0, TextToSpeech.SUCCESS)
        val result = resolution.awaitWithin()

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

        val resolution = resolver.startResolving()
        factory.reportStartOnMainThread(0, TextToSpeech.ERROR)
        val result = resolution.awaitWithin()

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

        val resolution = resolver.startResolving()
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
        val catalog = RecordingCatalog(calls, blockFirstRead = true)
        val resolver = deadlineResolver(factory, catalog)

        val timedOut = resolver.startResolving()
        factory.reportStartOnWorkerThread(0, TextToSpeech.SUCCESS)
        val result = timedOut.awaitWithin()

        assertFalse(result.hasUsableEngine)
        assertNull(result.handle)
        assertRetryWorksAndAbandonedEngineShutsDownOnce(resolver, factory, catalog)
    }

    /**
     * Cancelling from the main thread while setup is blocked inside the engine shuts the engine down exactly once, off
     * the main thread, even after the blocked read returns, and does not hold up the next attempt.
     */
    @Test
    fun cancellingDuringSetupShutsItsEngineDownOnceAndFreesTheNextAttempt() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val catalog = RecordingCatalog(calls, blockFirstRead = true)
        val resolver = deadlineResolver(factory, catalog)

        val cancelled = resolver.startResolving()
        factory.reportStartOnWorkerThread(0, TextToSpeech.SUCCESS)
        assertTrue("setup never started", catalog.awaitBlockedRead())
        cancelled.cancel()

        assertRetryWorksAndAbandonedEngineShutsDownOnce(resolver, factory, catalog)
        assertEquals(emptyList<String>(), calls.onMainThread())
    }

    /**
     * Connecting that blocks past the deadline yields an unusable result and does not hold up the next attempt. The
     * engine it returns late is shut down exactly once, off the main thread.
     */
    @Test
    fun timedOutConnectingShutsItsLateEngineDownOnceAndFreesTheNextAttempt() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls, blockFirstCreate = true)
        val resolver = deadlineResolver(factory, RecordingCatalog(calls))

        val result = resolver.startResolving().awaitWithin()
        val retry = resolver.startResolving()
        factory.reportStartOnWorkerThread(1, TextToSpeech.SUCCESS)
        val retried = retry.awaitWithin()

        assertFalse(result.hasUsableEngine)
        assertTrue("the next attempt waited for the blocked one", retried.hasUsableEngine)
        val late = factory.engine(0)
        assertEquals(0, late.shutdownCount)
        factory.unblockCreate()
        assertTrue("late engine never shut down", late.awaitShutdowns(1))
        assertFalse("late engine shut down twice", late.awaitShutdowns(2, LATE_SHUTDOWN_WAIT_MS))
        assertEquals(emptyList<String>(), calls.onMainThread())
        retried.handle?.release()
    }

    /**
     * Connecting that stalls before it creates the engine yields an unusable result and does not hold up the next
     * attempt. Once the stall ends, the abandoned attempt creates no engine.
     */
    @Test
    fun abandonedConnectingCreatesNoEngineAfterItsStallEnds() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val engineList = BlockingEngineList()
        val setup = CountingExecutor()
        val resolver =
            TtsEngineResolver(
                context,
                ttsFactory = factory,
                engineCatalog = RecordingCatalog(calls),
                initTimeoutMs = SETUP_DEADLINE_MS,
                bindableEngines = engineList::read,
                setupOn = setup,
            )

        val result = resolver.startResolving().awaitWithin()
        val retry = resolver.startResolving()
        factory.reportStartOnWorkerThread(0, TextToSpeech.SUCCESS)
        val retried = retry.awaitWithin()
        engineList.unblock()

        assertFalse(result.hasUsableEngine)
        assertTrue("the next attempt waited for the blocked one", retried.hasUsableEngine)
        assertTrue("abandoned connecting never ended", setup.awaitFinished(ABANDONED_AND_RETRY_TASKS))
        assertEquals("the abandoned attempt created an engine", 1, factory.createdCount())
        retried.handle?.release()
    }

    /**
     * Cancelling from the main thread once setup is queued but before a worker starts it skips setup: the cancelled
     * engine is never read, so no stalled read can hold up its shutdown, which runs exactly once.
     */
    @Test
    fun cancellingWhileSetupIsQueuedSkipsItAndShutsTheEngineDownOnce() {
        val calls = CallLog()
        val factory = RecordingTtsFactory(calls)
        val setup = HeldExecutor()
        val resolver =
            TtsEngineResolver(context, ttsFactory = factory, engineCatalog = RecordingCatalog(calls), setupOn = setup)

        val resolution = resolver.startResolving()
        setup.takeNext().runOnWorkerThread()
        factory.reportStartOnWorkerThread(0, TextToSpeech.SUCCESS)
        val queuedSetup = setup.takeNext()
        resolution.cancel()
        val engine = factory.engine(0)
        assertTrue("engine never shut down", engine.awaitShutdowns(1))
        queuedSetup.runOnWorkerThread()

        assertEquals("setup read the cancelled engine", emptyList<String>(), calls.all().filter { it in SETUP_CALLS })
        assertFalse("engine shut down twice", engine.awaitShutdowns(2, LATE_SHUTDOWN_WAIT_MS))
        assertEquals(emptyList<String>(), calls.onMainThread())
    }

    /** A resolver whose start deadline a blocked engine call runs out quickly. */
    private fun deadlineResolver(
        factory: RecordingTtsFactory,
        catalog: RecordingCatalog,
    ) = TtsEngineResolver(context, ttsFactory = factory, engineCatalog = catalog, initTimeoutMs = SETUP_DEADLINE_MS)

    /** Starts resolving on a background thread, as production callers do. */
    private fun TtsEngineResolver.startResolving() = scope.async { resolveTtsOnDispatcher { resolve() } }

    /**
     * Checks that a new attempt succeeds while engine 0's abandoned setup is still blocked, and that engine 0 stays
     * shut down exactly once after that setup runs to its end.
     */
    private fun assertRetryWorksAndAbandonedEngineShutsDownOnce(
        resolver: TtsEngineResolver,
        factory: RecordingTtsFactory,
        catalog: RecordingCatalog,
    ) {
        val retry = resolver.startResolving()
        factory.reportStartOnWorkerThread(1, TextToSpeech.SUCCESS)
        val retried = retry.awaitWithin()

        assertTrue("the next attempt waited for the blocked one", retried.hasUsableEngine)
        val abandoned = factory.engine(0)
        assertTrue("abandoned engine never shut down", abandoned.awaitShutdowns(1))
        catalog.unblockRead()
        assertTrue("abandoned setup never reached its last engine call", abandoned.awaitVoiceSet())
        assertFalse("abandoned engine shut down twice", abandoned.awaitShutdowns(2, LATE_SHUTDOWN_WAIT_MS))
        assertEquals(0, factory.engine(1).shutdownCount)
        retried.handle?.release()
    }

    /** Runs this task on a worker thread, as an executor would, and waits for it to end. */
    private fun Runnable.runOnWorkerThread() = thread(name = "tts-setup", block = ::run).join()

    /** Waits for this resolution without blocking anything it needs: the test reported the start already. */
    private fun Deferred<TtsResolutionResult>.awaitWithin() = runBlocking { withTimeout(WAIT_MS) { await() } }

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

    /** Bindable engine list whose first read blocks until released, like a stalled package query. */
    private class BlockingEngineList {
        private val reads = AtomicInteger()
        private val released = CountDownLatch(1)

        /** Lists the fixture engine, blocking the first read until [unblock]. */
        fun read(): Set<String> {
            if (reads.getAndIncrement() == 0) released.await(BLOCKED_CALL_LIMIT_MS, TimeUnit.MILLISECONDS)
            return setOf(ENGINE)
        }

        /** Lets the blocked read return. */
        fun unblock() = released.countDown()
    }

    /** Holds each task until the test takes it, so the test decides when a worker would pick it up. */
    private class HeldExecutor : Executor {
        private val tasks = LinkedBlockingQueue<Runnable>()

        /** Queues [command] without running it. */
        override fun execute(command: Runnable) = tasks.put(command)

        /** Waits for the next queued task and hands it to the test to run. */
        fun takeNext(): Runnable = checkNotNull(tasks.poll(WAIT_MS, TimeUnit.MILLISECONDS)) { "no task was queued" }
    }

    /** Runs each task on its own thread and counts the tasks that have ended. */
    private class CountingExecutor : Executor {
        private val finished = Semaphore(0)

        /** Runs [command] on a new thread and counts it once it ends. */
        override fun execute(command: Runnable) {
            thread(name = "tts-setup") {
                try {
                    command.run()
                } finally {
                    finished.release()
                }
            }
        }

        /** Waits until [count] tasks have ended. */
        fun awaitFinished(count: Int): Boolean = finished.tryAcquire(count, WAIT_MS, TimeUnit.MILLISECONDS)
    }

    /** Engine catalog that records its calls and can block the first default-engine read until released. */
    private class RecordingCatalog(
        private val calls: CallLog,
        private val blockFirstRead: Boolean = false,
    ) : TtsEngineCatalog {
        private val reads = AtomicInteger()
        private val readBlocked = CountDownLatch(1)
        private val readReleased = CountDownLatch(1)

        /** Waits until the first default-engine read is blocked. */
        fun awaitBlockedRead(): Boolean = readBlocked.await(WAIT_MS, TimeUnit.MILLISECONDS)

        /** Lets the blocked read return. */
        fun unblockRead() = readReleased.countDown()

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
            if (reads.getAndIncrement() == 0 && blockFirstRead) {
                readBlocked.countDown()
                readReleased.await(BLOCKED_CALL_LIMIT_MS, TimeUnit.MILLISECONDS)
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

    /**
     * Factory that keeps each engine and its start listener so the test can report the start where it chooses. It can
     * hold the first creation, after the engine exists, until released.
     */
    private class RecordingTtsFactory(
        private val calls: CallLog,
        private val blockFirstCreate: Boolean = false,
    ) : TtsFactory {
        private val engines = Collections.synchronizedList(mutableListOf<RecordingTextToSpeech>())
        private val listeners = Collections.synchronizedList(mutableListOf<TextToSpeech.OnInitListener>())
        private val created = List(MAX_ENGINES) { CountDownLatch(1) }
        private val createReleased = CountDownLatch(1)

        /** Creates a recording engine without reporting its start. */
        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech {
            val tts = RecordingTextToSpeech(context, calls)
            val index =
                synchronized(engines) {
                    engines += tts
                    listeners += listener
                    engines.lastIndex
                }
            created[index].countDown()
            if (index == 0 && blockFirstCreate) createReleased.await(BLOCKED_CALL_LIMIT_MS, TimeUnit.MILLISECONDS)
            return tts
        }

        /** Lets the held first creation return. */
        fun unblockCreate() = createReleased.countDown()

        /** Waits until the engine at [index] exists and returns it. */
        fun awaitEngine(index: Int): RecordingTextToSpeech {
            assertTrue("engine $index was never created", created[index].await(WAIT_MS, TimeUnit.MILLISECONDS))
            return engines[index]
        }

        /** How many engines were created. */
        fun createdCount(): Int = engines.size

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
        private val voiceSet = CountDownLatch(1)

        @Volatile
        private var current: Voice? = null

        /** How many times the engine was shut down. */
        val shutdownCount: Int get() = shutdowns.get()

        /** Waits up to [timeoutMs] for the [count]th shutdown and reports whether it happened. */
        fun awaitShutdowns(
            count: Int,
            timeoutMs: Long = WAIT_MS,
        ): Boolean = shutdownLatches[count - 1].await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Waits for setup's last engine call, the voice choice. */
        fun awaitVoiceSet(): Boolean = voiceSet.await(WAIT_MS, TimeUnit.MILLISECONDS)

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
            voiceSet.countDown()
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
        const val BLOCKED_CALL_LIMIT_MS = 10_000L
        const val LATE_SHUTDOWN_WAIT_MS = 500L

        /** The abandoned attempt's connect, then the retry's connect and setup. */
        const val ABANDONED_AND_RETRY_TASKS = 3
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
