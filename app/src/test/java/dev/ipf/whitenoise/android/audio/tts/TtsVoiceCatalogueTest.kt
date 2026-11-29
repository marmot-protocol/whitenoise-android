package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The catalogue connection opens only when used, reads voices once ready, and closes with its engine handle. */
@RunWith(RobolectricTestRunner::class)
class TtsVoiceCatalogueTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val offlineVoice = Voice("Offline", Locale.US, 300, 100, false, emptySet())
    private val connections = mutableListOf<CatalogueTextToSpeech>()
    private var initStatus: Int? = TextToSpeech.SUCCESS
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

        assertEquals(listOf(offlineVoice), handle.voiceCatalogue?.voices()?.toList())
        handle.release()

        assertEquals(1, connections.size)
        assertTrue(connections.single().shutDown)
    }

    /** A connection that never finishes starting, or fails to, yields no catalogue rather than blocking forever. */
    @Test
    fun unreadyOrFailedConnectionYieldsNoCatalogue() {
        initStatus = null
        assertNull(ConnectedTtsVoiceCatalogue(context, factory, "engine.a", readyTimeoutMs = 10).voices())

        initStatus = TextToSpeech.ERROR
        assertNull(ConnectedTtsVoiceCatalogue(context, factory, "engine.a").voices())
    }

    /**
     * A catalogue connection that failed to start is replaced at the next check, so a handle Refresh keeps recovers
     * once the engine does. The failed check itself still yields no catalogue, so its sentence stays in the app.
     */
    @Test
    fun failedConnectionIsReplacedAtTheNextCheck() {
        val handle = handle()
        initStatus = TextToSpeech.ERROR
        assertNull(handle.voiceCatalogue?.voices())

        initStatus = TextToSpeech.SUCCESS
        assertEquals(listOf(offlineVoice), handle.voiceCatalogue?.voices()?.toList())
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
        val catalogue = ConnectedTtsVoiceCatalogue(context, factory, "engine.a")
        val connection = connections.single()
        connection.readGate = readGate
        val threads = Executors.newFixedThreadPool(2)
        try {
            val read = threads.submit<Collection<Voice>?> { catalogue.voices() }
            assertTrue(connection.readStarted.await(5, TimeUnit.SECONDS))

            threads.submit(catalogue::release).get(1, TimeUnit.SECONDS)
            readGate.countDown()

            assertNull("a read in flight at release is void", read.get(5, TimeUnit.SECONDS))
            assertTrue(connection.closed.await(5, TimeUnit.SECONDS))
        } finally {
            threads.shutdownNow()
        }
    }

    /** A released connection is never read again. */
    @Test
    fun releasedConnectionIsNotRead() {
        val catalogue = ConnectedTtsVoiceCatalogue(context, factory, "engine.a")
        catalogue.release()

        assertNull(catalogue.voices())
        assertEquals(0, connections.single().reads)
    }

    /** A playback handle for engine.a whose catalogue connection comes from [factory]. */
    private fun handle() =
        TtsEngineHandle(
            textToSpeech = CatalogueTextToSpeech {},
            enginePackage = "engine.a",
            trust = EngineTrust.Local,
            openVoiceCatalogue = {
                // Closes in place, so a test sees the shutdown as soon as the handle is released.
                ConnectedTtsVoiceCatalogue(context, factory, "engine.a", closeOn = Runnable::run)
            },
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
