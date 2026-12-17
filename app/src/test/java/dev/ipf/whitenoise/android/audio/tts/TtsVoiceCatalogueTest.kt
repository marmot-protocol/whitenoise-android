package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import dev.ipf.whitenoise.android.audio.awaitSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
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

    /** Applied to each connection as it opens, before it reports its start, so a test can shape its first read. */
    @Volatile
    private var configure: (CatalogueTextToSpeech) -> Unit = {}
    private val factory =
        TtsFactory { _, listener, engine ->
            assertEquals("engine.a", engine)
            CatalogueTextToSpeech(listener).also { connection ->
                connections += connection
                configure(connection)
                initStatus?.let(listener::onInit)
            }
        }

    /** A handle that never checks a voice never opens a second connection, and releasing it opens none. */
    @Test
    fun unusedHandleNeverOpensACatalogueConnection() {
        handle().release()

        assertTrue(connections.isEmpty())
    }

    /**
     * Creating a catalogue, as attaching an engine does on the main thread, neither looks up the engines Android could
     * bind nor opens a connection. Both wait for the first check, which runs off the main thread.
     */
    @Test
    fun catalogueOpensNothingUntilItsFirstCheck() {
        var lookups = 0
        val catalogue =
            ConnectedTtsVoiceCatalogue(
                context,
                factory,
                "engine.a",
                fallbackEngines = { fallbackEngines.also { lookups++ } },
                closeOn = Runnable::run,
            )

        assertEquals(0, lookups)
        assertTrue(connections.isEmpty())
        assertEquals(listOf(offlineVoice), catalogue.read().listed())
        assertEquals(1, connections.size)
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
        val opened = gatedConnection(readGate)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val read = threads.submit<TtsVoiceRead> { catalogue.read() }
            val connection = opened.get(5, TimeUnit.SECONDS)
            connection.readStarted.awaitSignal()

            threads.submit(catalogue::release).get(1, TimeUnit.SECONDS)
            readGate.countDown()

            assertSame("a read in flight at release is void", TtsVoiceRead.Unreadable, read.get(5, TimeUnit.SECONDS))
            connection.closed.awaitSignal()
        } finally {
            threads.shutdownNow()
        }
    }

    /**
     * Releasing a catalogue while its first check is still opening the connection, as engine replacement on the main
     * thread can, returns before that open does. The late connection is then closed rather than kept, and its check
     * yields no catalogue.
     */
    @Test
    fun releaseDuringTheFirstOpenReturnsAtOnceAndClosesTheLateConnection() {
        val opening = CountDownLatch(1)
        val bindGate = CountDownLatch(1)
        configure = {
            opening.countDown()
            bindGate.awaitSignal()
        }
        val catalogue = ConnectedTtsVoiceCatalogue(context, factory, "engine.a", fallbackEngines = { fallbackEngines })
        val threads = Executors.newFixedThreadPool(2)
        try {
            val read = threads.submit<TtsVoiceRead> { catalogue.read() }
            opening.awaitSignal()

            try {
                threads.submit(catalogue::release).get(1, TimeUnit.SECONDS)
            } finally {
                bindGate.countDown()
            }

            assertSame("released mid-open, it lists nothing", TtsVoiceRead.Unreadable, read.get(5, TimeUnit.SECONDS))
            connections.single().closed.awaitSignal("the late connection is closed")
            assertEquals(0, connections.single().reads)
        } finally {
            threads.shutdownNow()
        }
    }

    /**
     * A connection whose start is never reported is replaced at the next check rather than waited on again, so the
     * catalogue recovers once the engine starts.
     */
    @Test
    fun connectionThatNeverStartsIsReplacedAtTheNextCheck() {
        initStatus = null
        val catalogue = catalogue(readyTimeoutMs = 10, openOn = Runnable::run)
        assertSame(TtsVoiceRead.Unreadable, catalogue.read())

        initStatus = TextToSpeech.SUCCESS
        assertEquals(listOf(offlineVoice), catalogue.read().listed())
        assertEquals(2, connections.size)
        assertTrue("the connection that never started is closed", connections.first().shutDown)
    }

    /**
     * A started connection whose read answers nothing, as a connection Android has disconnected does, is replaced at
     * the next check rather than kept and refusing every later sentence.
     */
    @Test
    fun connectionThatAnswersNothingIsReplacedAtTheNextCheck() {
        val catalogue = catalogue()
        configure = { it.answersNothing = true }
        assertSame(TtsVoiceRead.Unreadable, catalogue.read())

        configure = {}
        assertEquals(listOf(offlineVoice), catalogue.read().listed())
        assertEquals(2, connections.size)
        assertTrue("the connection that answered nothing is closed", connections.first().shutDown)
    }

    /** A released connection is closed and never read again, and a check after release opens no other. */
    @Test
    fun releasedConnectionIsNotRead() {
        val catalogue = catalogue()
        assertEquals(listOf(offlineVoice), catalogue.read().listed())
        catalogue.release()

        assertSame(TtsVoiceRead.Unreadable, catalogue.read())
        assertEquals(1, connections.single().reads)
        assertTrue(connections.single().shutDown)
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
        val opened = gatedConnection(readGate)
        val thread = Executors.newSingleThreadExecutor()
        try {
            val read = thread.submit<TtsVoiceRead> { catalogue.read() }
            val first = opened.get(5, TimeUnit.SECONDS)
            configure = {}
            first.readStarted.awaitSignal()
            fallbackEngines = setOf("engine.a", "engine.b")
            readGate.countDown()

            assertSame(TtsVoiceRead.EngineUnverified, read.get(5, TimeUnit.SECONDS))
        } finally {
            thread.shutdownNow()
        }
        assertTrue("the unverified connection is closed", connections.first().shutDown)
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
     * Android binds its default engine, or its first-ranked system engine when the default is gone. Every system engine
     * sharing the top priority could be first-ranked, so all of them count, and a default that is not installed does
     * not.
     */
    @Test
    fun bindableEnginesAreTheDefaultAndTheTopRankedSystemEngines() {
        val packages = shadowOf(context.packageManager)
        packages.addResolveInfoForIntent(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            listOf(
                ttsService("engine.user", system = false, priority = 0),
                ttsService("engine.top1", system = true, priority = 5),
                ttsService("engine.top2", system = true, priority = 5),
                ttsService("engine.low", system = true, priority = 1),
            ),
        )
        val settings = context.contentResolver

        Settings.Secure.putString(settings, Settings.Secure.TTS_DEFAULT_SYNTH, "engine.user")
        assertEquals(setOf("engine.user", "engine.top1", "engine.top2"), androidBindableEnginePackages(context))

        Settings.Secure.putString(settings, Settings.Secure.TTS_DEFAULT_SYNTH, "engine.removed")
        assertEquals(setOf("engine.top1", "engine.top2"), androidBindableEnginePackages(context))
    }

    @Test
    fun routeChangesWhenTheSelectedEngineServiceBecomesUnavailable() {
        val packages = shadowOf(context.packageManager)
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        packages.addResolveInfoForIntent(
            intent,
            listOf(
                ttsService("engine.user", system = false, priority = 0),
                ttsService("engine.system", system = true, priority = 0),
            ),
        )
        val route = TtsProviderRoute(context, { androidBindableEnginePackages(context) }, "engine.user")
        assertTrue(route.isCurrent())

        packages.removeResolveInfosForIntent(intent, "engine.user")

        assertFalse(route.isCurrent())
    }

    /** Pre-warming opens a connection only when sole-bindable and never reads voices or opens after release. */
    @Test
    fun catalogueWarmUpPreOpensOnlyWhenSoleBindableAndBeforeRelease() {
        fallbackEngines = setOf("engine.a", "engine.b")
        val blocked = catalogue()
        blocked.warmUp()
        assertTrue(connections.isEmpty())

        fallbackEngines = setOf("engine.a")
        val active = catalogue()
        active.warmUp()
        active.warmUp()
        assertEquals(1, connections.size)
        assertEquals(0, connections.single().reads)

        active.release()
        assertTrue(connections.single().shutDown)
        active.warmUp()
        assertEquals(1, connections.size)
    }

    /** A fresh post-read snapshot is consumed once by its own route and never leaks across routes or exceptions. */
    @Test
    fun providerRouteConsumesMatchingPostReadSnapshotOnceWithoutLeakingAcrossRoutes() {
        val packages = shadowOf(context.packageManager)
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        packages.addResolveInfoForIntent(intent, listOf(ttsService("engine.a", system = true, priority = 0)))
        Settings.Secure.putString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH, "engine.a")

        val routeA = TtsProviderRoute(context, bindableEngines = null, requestedEngine = "engine.a")
        val routeB = TtsProviderRoute(context, bindableEngines = null, requestedEngine = "engine.a")
        val snapshotForA = captureAndroidTtsServices(context, ownerRoute = routeA)

        // Mutate live PackageManager state after capturing snapshotForA so live reads return false.
        packages.removeResolveInfosForIntent(intent, "engine.a")

        // Cross-route isolation: routeB must not consume routeA's snapshot and must see the live removal.
        assertFalse(withPostReadServicesSnapshot(snapshotForA) { routeB.isCurrent() })

        // Single-use consumption: 1st call consumes snapshotForA (true), 2nd call performs a fresh live read (false).
        withPostReadServicesSnapshot(snapshotForA) {
            assertTrue(routeA.isCurrent())
            assertFalse(routeA.isCurrent())
        }

        // Exception cleanup: throwing before consumption must still clear the ThreadLocal in finally.
        assertThrows(IllegalStateException::class.java) {
            withPostReadServicesSnapshot(snapshotForA) { error("boom") }
        }
        assertFalse(routeA.isCurrent())
    }

    /** One installed speech engine service as the package manager lists it. */
    private fun ttsService(
        packageName: String,
        system: Boolean,
        priority: Int,
    ) = ResolveInfo().apply {
        this.priority = priority
        serviceInfo =
            ServiceInfo().apply {
                this.packageName = packageName
                name = "$packageName.Service"
                applicationInfo =
                    ApplicationInfo().apply {
                        this.packageName = packageName
                        flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
                    }
            }
    }

    /** A catalogue for engine.a that closes connections in place, so a test sees each shutdown at once. */
    private fun catalogue(
        readyTimeoutMs: Long = 5_000L,
        openOn: Executor? = null,
    ) = ConnectedTtsVoiceCatalogue(
        context,
        factory,
        "engine.a",
        fallbackEngines = { fallbackEngines },
        readyTimeoutMs = readyTimeoutMs,
        closeOn = Runnable::run,
    ).apply {
        openOn?.let { this.openOn = it }
    }

    /** Holds the next connection's reads on [readGate] and completes with that connection once it opens. */
    private fun gatedConnection(readGate: CountDownLatch): CompletableFuture<CatalogueTextToSpeech> {
        val opened = CompletableFuture<CatalogueTextToSpeech>()
        configure = { connection ->
            connection.readGate = readGate
            opened.complete(connection)
        }
        return opened
    }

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

        /** When set, each read answers null, as Android does once a connection is lost. */
        @Volatile
        var answersNothing = false

        /** Counts the catalogue read, holding the connection on [readGate]. */
        override fun getVoices(): MutableSet<Voice>? =
            synchronized(this) {
                reads++
                readStarted.countDown()
                readGate?.awaitSignal()
                if (answersNothing) null else mutableSetOf(offlineVoice)
            }

        /** Records the shutdown without a framework connection, once no read holds the connection. */
        override fun shutdown() =
            synchronized(this) {
                shutDown = true
                closed.countDown()
            }
    }
}
