package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The catalogue connection opens only when used, reads voices once ready, closes with its engine handle, and
 * vouches for the playback engine only while Android has no other engine to bind in its place.
 */
@RunWith(RobolectricTestRunner::class)
class TtsVoiceCatalogueTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val offlineVoice = Voice("Offline", Locale.US, 300, 100, false, emptySet())
    private val connections = mutableListOf<CatalogueTextToSpeech>()
    private var initStatus: Int? = TextToSpeech.SUCCESS

    /** Every engine Android could bind instead of engine.a, as the catalogue sees it at each check. */
    @Volatile
    private var fallbackEngines = setOf("engine.a")
    private val factory =
        TtsFactory { _, listener, engine ->
            assertEquals("engine.a", engine)
            CatalogueTextToSpeech(listener).also { connection ->
                connections += connection
                initStatus?.let(listener::onInit)
            }
        }

    /** A handle that never checks a voice never opens a second connection, and releasing it opens none. */
    @Test
    fun unusedHandleNeverOpensACatalogueConnection() {
        handle().release()

        assertTrue(connections.isEmpty())
    }

    /** The catalogue connection opens on first use and shuts down with its handle. */
    @Test
    fun catalogueConnectionClosesWithItsHandle() {
        val handle = handle()

        assertEquals(listOf(offlineVoice), handle.voiceCatalogue?.read()?.listed())
        handle.release()

        assertEquals(1, connections.size)
        assertTrue(connections.single().shutDown)
    }

    /** A connection that never finishes starting, or fails to, yields no catalogue rather than blocking forever. */
    @Test
    fun unreadyOrFailedConnectionYieldsNoCatalogue() {
        initStatus = null
        assertSame(TtsVoiceRead.Unreadable, catalogue(readyTimeoutMs = 10).read())

        initStatus = TextToSpeech.ERROR
        assertSame(TtsVoiceRead.Unreadable, catalogue().read())
    }

    /**
     * A catalogue connection that failed to start is replaced at the next check, so a handle Refresh keeps recovers
     * once the engine does. The failed check itself still yields no catalogue, so its sentence stays in the app.
     */
    @Test
    fun failedConnectionIsReplacedAtTheNextCheck() {
        val handle = handle()
        initStatus = TextToSpeech.ERROR
        assertSame(TtsVoiceRead.Unreadable, handle.voiceCatalogue?.read())

        initStatus = TextToSpeech.SUCCESS
        assertEquals(listOf(offlineVoice), handle.voiceCatalogue?.read()?.listed())
        assertEquals(2, connections.size)
        assertTrue("the failed connection is closed", connections.first().shutDown)

        handle.release()
        assertTrue(connections.last().shutDown)
    }

    /**
     * Releasing a catalogue while a read holds its connection, as engine replacement on the main thread can, returns at
     * once. The read in flight then yields no catalogue, and the connection closes once that read lets go of it.
     */
    @Test
    fun releaseDuringAReadReturnsAtOnceAndVoidsTheRead() {
        val readGate = CountDownLatch(1)
        // Closes on its own executor, as in production, since Android's shutdown waits for the read in flight.
        val catalogue = ConnectedTtsVoiceCatalogue(context, factory, "engine.a", fallbackEngines = { fallbackEngines })
        val connection = connections.single()
        connection.readGate = readGate
        val threads = Executors.newFixedThreadPool(2)
        try {
            val read = threads.submit<TtsVoiceRead> { catalogue.read() }
            assertTrue(connection.readStarted.await(5, TimeUnit.SECONDS))

            threads.submit(catalogue::release).get(1, TimeUnit.SECONDS)
            readGate.countDown()

            assertSame("a read in flight at release is void", TtsVoiceRead.Unreadable, read.get(5, TimeUnit.SECONDS))
            assertTrue(connection.closed.await(5, TimeUnit.SECONDS))
        } finally {
            threads.shutdownNow()
        }
    }

    /** A released connection is never read again. */
    @Test
    fun releasedConnectionIsNotRead() {
        val catalogue = catalogue()
        catalogue.release()

        assertSame(TtsVoiceRead.Unreadable, catalogue.read())
        assertEquals(0, connections.single().reads)
    }

    /**
     * While Android could bind another engine in place of engine.a, no catalogue connection is opened and the check is
     * left to the playback connection: a fallback engine listing a voice of the same name must not vouch for it.
     */
    @Test
    fun noConnectionOpensWhileAnotherEngineCouldBeBound() {
        fallbackEngines = setOf("engine.a", "engine.b")
        val catalogue = catalogue()

        assertSame(TtsVoiceRead.EngineUnverified, catalogue.read())
        assertTrue(connections.isEmpty())
    }

    /**
     * A connection opened while engine.a was the only engine Android could bind is closed once another one could be,
     * even mid-read, and is never trusted again. Once engine.a is again the only one, a fresh connection answers.
     */
    @Test
    fun connectionIsClosedOnceAnotherEngineCouldBeBound() {
        val readGate = CountDownLatch(1)
        val catalogue = catalogue()
        val first = connections.single()
        first.readGate = readGate
        val thread = Executors.newSingleThreadExecutor()
        try {
            val read = thread.submit<TtsVoiceRead> { catalogue.read() }
            assertTrue(first.readStarted.await(5, TimeUnit.SECONDS))
            fallbackEngines = setOf("engine.a", "engine.b")
            readGate.countDown()

            assertSame(TtsVoiceRead.EngineUnverified, read.get(5, TimeUnit.SECONDS))
        } finally {
            thread.shutdownNow()
        }
        assertTrue("the unverified connection is closed", first.shutDown)
        assertSame(TtsVoiceRead.EngineUnverified, catalogue.read())

        fallbackEngines = setOf("engine.a")
        assertEquals(listOf(offlineVoice), catalogue.read().listed())
        assertEquals(2, connections.size)
    }

    /** A failed lookup of the engines Android could bind proves nothing, so the catalogue does not vouch. */
    @Test
    fun failedFallbackLookupLeavesTheEngineUnverified() {
        val catalogue =
            ConnectedTtsVoiceCatalogue(context, factory, "engine.a", fallbackEngines = { error("no package list") })

        assertSame(TtsVoiceRead.EngineUnverified, catalogue.read())
        assertTrue(connections.isEmpty())
    }

    /**
     * The engines Android could bind in place of a requested one are its default engine and its first-ranked engine,
     * so a catalogue connection is trusted only when both are the engine it asked for.
     */
    @Test
    fun fallbackEnginesNameTheDefaultAndTheFirstRankedEngine() {
        val tts = CatalogueTextToSpeech {}
        assertEquals(
            setOf("engine.a", "engine.z"),
            engineCatalog(listOf("engine.z", "engine.a"), default = "engine.a").fallbackEnginePackages(tts),
        )
        assertEquals(setOf("engine.a"), engineCatalog(listOf("engine.a"), default = null).fallbackEnginePackages(tts))
    }

    /** An engine list in Android's ranking order, with [default] as Android's default engine. */
    private fun engineCatalog(
        ranked: List<String>,
        default: String?,
    ) = object : TtsEngineCatalog {
        /** The engines in ranking order. */
        override fun installedEngines(tts: TextToSpeech) = ranked.map { TextToSpeech.EngineInfo().apply { name = it } }

        /** Android's default engine. */
        override fun defaultEnginePackage(tts: TextToSpeech) = default

        /** Never known, as on Android. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String? = null
    }

    /** A catalogue for engine.a that closes connections in place, so a test sees each shutdown at once. */
    private fun catalogue(readyTimeoutMs: Long = 5_000L) =
        ConnectedTtsVoiceCatalogue(
            context,
            factory,
            "engine.a",
            fallbackEngines = { fallbackEngines },
            readyTimeoutMs = readyTimeoutMs,
            closeOn = Runnable::run,
        )

    /** The voices a read listed, or null when it listed none. */
    private fun TtsVoiceRead.listed(): List<Voice>? = (this as? TtsVoiceRead.Listed)?.voices?.toList()

    /** A playback handle for engine.a whose catalogue connection comes from [factory]. */
    private fun handle() =
        TtsEngineHandle(
            textToSpeech = CatalogueTextToSpeech {},
            enginePackage = "engine.a",
            trust = EngineTrust.Local,
            openVoiceCatalogue = { catalogue() },
        )

    /**
     * A connection that lists one installed voice and records reads and shutdown. Like Android, it runs one call at a
     * time, so a shutdown waits for a read in flight.
     */
    private inner class CatalogueTextToSpeech(
        listener: OnInitListener,
    ) : TextToSpeech(RuntimeEnvironment.getApplication(), listener) {
        var reads = 0
            private set

        @Volatile
        var shutDown = false
            private set

        /** When set, holds each read, and with it this connection, until a test releases it. */
        @Volatile
        var readGate: CountDownLatch? = null
        val readStarted = CountDownLatch(1)
        val closed = CountDownLatch(1)

        /** Counts the catalogue read, holding the connection on [readGate]. */
        override fun getVoices(): MutableSet<Voice> =
            synchronized(this) {
                reads++
                readStarted.countDown()
                readGate?.await(5, TimeUnit.SECONDS)
                mutableSetOf(offlineVoice)
            }

        /** Records the shutdown without a framework connection, once no read holds the connection. */
        override fun shutdown() =
            synchronized(this) {
                shutDown = true
                closed.countDown()
            }
    }
}
