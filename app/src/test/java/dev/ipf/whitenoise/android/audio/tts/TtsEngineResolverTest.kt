package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsEngineResolverTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** A started engine that lists no engines is not usable and yields no handle. */
    @Test
    fun emptyEngineListIsNotUsable() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog = FakeTtsEngineCatalog(engines = emptyList()),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertFalse(result.hasUsableEngine)
            assertTrue(result.engines.isEmpty())
            assertNull(result.handle)
        }

    @Test
    fun successfulDiscoveryWithInstalledEnginesIsUsableBeforeSelection() {
        val result =
            TtsResolutionResult(
                status = TextToSpeech.SUCCESS,
                engines = listOf(TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown)),
                defaultEnginePackage = "com.google.android.tts",
                handle = null,
            )

        assertTrue(result.hasUsableEngine)
    }

    /** A failed engine start yields an unusable result without a handle. */
    @Test
    fun initFailureIsNotUsableAndQuiet() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("com.google.android.tts", "Google")),
                        ),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.ERROR)
            val result = deferred.await()

            assertFalse(result.hasUsableEngine)
            assertNull(result.handle)
        }

    /** Concurrent resolutions start one engine at a time, the second only after the first finishes. */
    @Test
    fun concurrentResolutionRequestsInitializeOneEngineAtATime() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("app.grapheneos.speechservices", "GrapheneOS")),
                            defaultEngine = "app.grapheneos.speechservices",
                        ),
                )

            val first = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }

            assertEquals(1, factory.creationCount)
            factory.completeInit(TextToSpeech.SUCCESS)
            first.await()
            yield()

            assertEquals(2, factory.creationCount)
            assertEquals(0, factory.instances.first().shutdownCount)
            factory.completeInit(TextToSpeech.SUCCESS)
            val secondResult = second.await()
            assertTrue(secondResult.hasUsableEngine)
            assertEquals(0, factory.instances.first().shutdownCount)
            first.await().handle?.release()
            secondResult.handle?.release()
            Unit
        }

    /** A successful start with installed engines returns a handle for the default engine, with unknown trust. */
    @Test
    fun successWithEnginesReturnsConfiguredHandle() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("com.github.olga_yakovleva.rhvoice.android", "RHVoice")),
                            defaultEngine = "com.github.olga_yakovleva.rhvoice.android",
                        ),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertTrue(result.hasUsableEngine)
            assertEquals(EngineTrust.Unknown, result.handle?.trust)
            assertEquals("com.github.olga_yakovleva.rhvoice.android", result.handle?.enginePackage)
            assertNotNull(result.handle?.textToSpeech)
            result.handle?.release()
            Unit
        }

    @Test
    fun preferredEnginePackageUsesInstalledDefaultWithoutOverride() {
        val resolver = TtsEngineResolver(context)
        val engines =
            listOf(
                TtsEngineInfo("app.grapheneos.speechservices", "GrapheneOS", EngineTrust.Local),
                TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown),
            )

        assertEquals(
            "app.grapheneos.speechservices",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "app.grapheneos.speechservices",
                selectedOverride = null,
            ),
        )
    }

    @Test
    fun preferredEnginePackageUsesInstalledDefaultUnlessOverridden() {
        val resolver = TtsEngineResolver(context)
        val engines =
            listOf(
                TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown),
                TtsEngineInfo("com.github.olga_yakovleva.rhvoice.android", "RHVoice", EngineTrust.Local),
            )

        assertEquals(
            "com.google.android.tts",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "com.google.android.tts",
                selectedOverride = null,
            ),
        )
        assertEquals(
            "com.github.olga_yakovleva.rhvoice.android",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "com.google.android.tts",
                selectedOverride = "com.github.olga_yakovleva.rhvoice.android",
            ),
        )
        assertEquals(
            "com.google.android.tts",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "com.google.android.tts",
                selectedOverride = "com.example.uninstalled",
            ),
        )
        assertNull(
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "com.example.uninstalled",
                selectedOverride = null,
            ),
        )
    }

    @Test
    fun preferredEnginePackageFallsBackWhenStoredOverrideIsNoLongerInstalled() {
        val resolver = TtsEngineResolver(context)
        val engines =
            listOf(
                TtsEngineInfo("app.grapheneos.speechservices", "GrapheneOS", EngineTrust.Local),
                TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown),
            )

        assertEquals(
            "app.grapheneos.speechservices",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "app.grapheneos.speechservices",
                selectedOverride = "com.example.uninstalled",
            ),
        )
    }

    @Test
    fun engineChoiceIsShownForUnknownDefaultIncludingSoleEngine() {
        val localDefault =
            TtsEngineChoice(
                defaultPackage = "app.grapheneos.speechservices",
                engines =
                    listOf(
                        TtsEngineInfo("app.grapheneos.speechservices", "GrapheneOS", EngineTrust.Local),
                        TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown),
                    ),
            )
        val unknownDefault = localDefault.copy(defaultPackage = "com.google.android.tts")
        val soleUnknownDefault =
            unknownDefault.copy(
                engines = listOf(TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown)),
            )

        assertFalse(localDefault.showEngineChooser)
        assertTrue(unknownDefault.showEngineChooser)
        assertTrue(soleUnknownDefault.showEngineChooser)
    }

    @Test
    fun preferredEnginePackageUsesOnlyInstalledEngineEvenWhenUnknown() {
        val resolver = TtsEngineResolver(context)
        val engines = listOf(TtsEngineInfo("com.google.android.tts", "Google", EngineTrust.Unknown))

        assertEquals(
            "com.google.android.tts",
            resolver.preferredEnginePackage(
                engines = engines,
                defaultPackage = "com.google.android.tts",
                selectedOverride = null,
            ),
        )
    }

    /** An engine that reports a failed start while it is created is shut down once. */
    @Test
    fun immediateInitFailureAfterCallbackShutsDownCandidate() =
        runTest {
            val factory = ImmediateStatusTtsFactory(TextToSpeech.ERROR)
            val resolver =
                TtsEngineResolver(
                    context,
                    ttsFactory = factory,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                )

            val result = resolver.resolve()

            assertFalse(result.hasUsableEngine)
            assertNull(result.handle)
            assertEquals(1, factory.instance.shutdownCount)
        }

    /** Cancelling while the engine starts shuts it down once. */
    @Test
    fun cancellationShutsDownPendingCandidate() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    ttsFactory = factory,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                )

            val resolution = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve() }
            resolution.cancelAndJoin()

            assertEquals(1, factory.instances.single().shutdownCount)
        }

    /** A missing requested engine keeps the engine list usable, yields no handle and shuts the engine down once. */
    @Test
    fun requestedEngineMissingKeepsSuccessfulDiscoveryUsableWithoutUsingDefault() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("app.grapheneos.speechservices", "GrapheneOS")),
                            defaultEngine = "app.grapheneos.speechservices",
                        ),
                )

            val deferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    resolver.resolve("com.example.missing")
                }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertTrue(result.hasUsableEngine)
            assertEquals("app.grapheneos.speechservices", result.defaultEnginePackage)
            assertEquals(1, result.engines.size)
            assertNull(result.handle)
            assertEquals(1, factory.instances.single().shutdownCount)
        }

    /** Without a default engine, discovery stays usable, picks no engine and shuts the engine down once. */
    @Test
    fun missingDefaultKeepsSuccessfulDiscoveryUsableWithoutGuessingAnEngine() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines =
                                listOf(
                                    engineInfo("com.example.zulu", "Zulu"),
                                    engineInfo("com.example.alpha", "Alpha"),
                                ),
                        ),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve() }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertTrue(result.hasUsableEngine)
            assertNull(result.handle)
            assertEquals(1, factory.instances.single().shutdownCount)
        }

    @Test
    fun offlineFallbackAppliesHighestQualityInstalledVoiceInRequestedLanguage() {
        val current = voice("current-network", Locale.US, quality = 500, networkRequired = true)
        val lowerQualityEnglish = voice("english-low", Locale.UK, quality = 200)
        val higherQualityEnglish = voice("english-high", Locale.CANADA, quality = 400)
        val unrelated = voice("french-highest", Locale.FRANCE, quality = 500)
        val applied = mutableListOf<Voice>()

        val resolution =
            applyAutomaticVoice(current, setOf(current, lowerQualityEnglish, higherQualityEnglish, unrelated)) {
                applied.add(it)
                TextToSpeech.SUCCESS
            }

        assertSame(higherQualityEnglish, applied.single())
        assertEquals(TtsVoiceKey("engine.a", "english-high", "en-CA"), resolution.effectiveKey)
    }

    @Test
    fun offlineFallbackExcludesCurrentNetworkVoiceWhenCatalogHasAnotherLanguage() {
        val current = voice("current", Locale.US, quality = 300, networkRequired = true)
        val unrelated = voice("french", Locale.FRANCE, quality = 500)

        val resolution = applyAutomaticVoice(current, setOf(unrelated))

        assertNull(resolution.effectiveKey)
    }

    @Test
    fun offlineFallbackExcludesCurrentNetworkVoiceWhenCatalogIsEmpty() {
        val current = voice("current", Locale.US, quality = 300, networkRequired = true)

        val resolution = applyAutomaticVoice(current, emptySet())

        assertNull(resolution.effectiveKey)
    }

    /** A verified substitute engine is reported by the package Android connected, with unknown trust. */
    @Test
    fun verifiedFallbackReportsActualPackageWithUnknownTrust() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines =
                                listOf(
                                    engineInfo("com.github.olga_yakovleva.rhvoice.android", "RHVoice"),
                                    engineInfo("com.google.android.tts", "Google"),
                                ),
                            defaultEngine = "com.google.android.tts",
                            connectedEngineForRequest = { requested ->
                                when (requested) {
                                    "com.github.olga_yakovleva.rhvoice.android" -> "com.google.android.tts"
                                    else -> requested ?: "com.google.android.tts"
                                }
                            },
                        ),
                )

            val deferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    resolver.resolve("com.github.olga_yakovleva.rhvoice.android")
                }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertNotNull(result.handle)
            assertEquals(EngineTrust.Unknown, result.handle?.trust)
            assertEquals("com.google.android.tts", result.handle?.enginePackage)
            assertEquals(true, result.handle?.connectedPackageVerified)
            result.handle?.release()
            Unit
        }

    /** A verified connection to a previously allowlisted package still has unknown trust. */
    @Test
    fun explicitEngineRequestHasUnknownTrustWhenConnectedPackageMatches() =
        runTest {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("app.grapheneos.speechservices", "GrapheneOS")),
                            defaultEngine = "app.grapheneos.speechservices",
                            connectedEngineForRequest = { requested ->
                                requested ?: "app.grapheneos.speechservices"
                            },
                        ),
                )

            val deferred =
                async(start = CoroutineStart.UNDISPATCHED) {
                    resolver.resolve("app.grapheneos.speechservices")
                }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertNotNull(result.handle)
            assertEquals(EngineTrust.Unknown, result.handle?.trust)
            assertEquals(true, result.handle?.connectedPackageVerified)
            assertEquals("app.grapheneos.speechservices", result.handle?.enginePackage)
            result.handle?.release()
            Unit
        }

    @Test
    fun productionCatalogNeverClaimsDefaultOrExplicitEngineIsConnected() {
        val tts = TrackingTextToSpeech(context)
        try {
            assertNull(AndroidTtsEngineCatalog.connectedEnginePackage(tts, null))
            assertNull(AndroidTtsEngineCatalog.connectedEnginePackage(tts, "com.google.android.tts"))
        } finally {
            tts.shutdown()
        }
    }

    /** The default engine connects unverified and with unknown trust, even for engines that were once allowlisted. */
    @Test
    fun defaultBootstrapTreatsPreviouslyAllowlistedEnginesAsUnknown() =
        runTest {
            val localDefault = "com.github.olga_yakovleva.rhvoice.android"
            val engines =
                listOf(
                    engineInfo(localDefault, "RHVoice"),
                    engineInfo("app.grapheneos.speechservices", "GrapheneOS"),
                    engineInfo("com.reecedunn.espeak", "eSpeak"),
                )
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog = FakeTtsEngineCatalog(engines, localDefault) { null },
                    bindableEngines = { engines.map { it.name }.toSet() },
                )
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            val resolution = deferred.await()
            val handle = requireNotNull(resolution.handle)
            assertEquals(localDefault, handle.enginePackage)
            assertEquals(EngineTrust.Unknown, handle.trust)
            assertFalse(handle.connectedPackageVerified)
            assertEquals(List(engines.size) { EngineTrust.Unknown }, resolution.engines.map { it.trust })
            handle.release()
        }

    /** The resolver's own deadline during construction releases its candidate and returns quietly. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun initTimeoutReturnsQuietUnusableResultAndShutsDownCandidate() =
        runTest {
            val factory =
                ControllableTtsFactory(
                    beforeReturn = {
                        testScheduler.advanceTimeBy(50L)
                        testScheduler.runCurrent()
                    },
                )
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    initTimeoutMs = 50L,
                )

            val resolution = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            val result = resolution.await()

            assertFalse(resolution.isCancelled)
            assertEquals(TtsResolutionResult(TextToSpeech.ERROR, emptyList(), null, handle = null), result)
            assertEquals(1, factory.instances.single().shutdownCount)
        }

    /** Caller cancellation propagates out of resolve and shuts the engine down once. */
    @Test
    fun externalCancellationStillPropagatesFromResolve() {
        runBlocking {
            val factory = ControllableTtsFactory()
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    initTimeoutMs = 5_000L,
                )

            val resolution = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve() }
            resolution.cancelAndJoin()

            assertEquals(1, factory.instances.single().shutdownCount)
            assertThrows(CancellationException::class.java) {
                runBlocking { resolution.await() }
            }
        }
    }

    /** A caller deadline before the factory returns must not become an ordinary engine error. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun outerTimeoutCancellationStillPropagatesFromResolve() =
        runTest {
            val factory =
                ControllableTtsFactory(
                    beforeReturn = {
                        testScheduler.advanceTimeBy(50L)
                        testScheduler.runCurrent()
                    },
                )
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    initTimeoutMs = 5_000L,
                )

            val resolution =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(50L) { resolver.resolve() }
                }

            assertTrue(resolution.isCancelled)
            assertThrows(TimeoutCancellationException::class.java) {
                runBlocking { resolution.await() }
            }
            assertEquals(1, factory.instances.single().shutdownCount)
        }

    /** When the best offline voice cannot be set, the next offline candidate is applied. */
    @Test
    fun offlineVoiceTriesNextCandidateWhenHighestQualitySetVoiceFails() =
        runTest {
            val current = voice("current-network", Locale.US, quality = 300, networkRequired = true)
            val lowerQualityEnglish = voice("english-low", Locale.UK, quality = 200)
            val higherQualityEnglish = voice("english-high", Locale.CANADA, quality = 400)
            val factory =
                VoiceConfigurableTtsFactory(
                    currentVoice = current,
                    voices = setOf(current, lowerQualityEnglish, higherQualityEnglish),
                    setVoiceResults =
                        mapOf(
                            higherQualityEnglish to TextToSpeech.ERROR,
                            lowerQualityEnglish to TextToSpeech.SUCCESS,
                        ),
                )
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("com.google.android.tts", "Google")),
                            defaultEngine = "com.google.android.tts",
                        ),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertTrue(result.hasUsableEngine)
            assertNotNull(result.handle)
            assertEquals(lowerQualityEnglish, factory.instance.voice)
            result.handle?.release()
            Unit
        }

    /** When no offline candidate can be set, the engine keeps its current voice. */
    @Test
    fun offlineVoiceKeepsCurrentWhenAllCandidatesFailSetVoice() =
        runTest {
            val current = voice("current-network", Locale.US, quality = 300, networkRequired = true)
            val offlineEnglish = voice("english-offline", Locale.UK, quality = 400)
            val factory =
                VoiceConfigurableTtsFactory(
                    currentVoice = current,
                    voices = setOf(current, offlineEnglish),
                    setVoiceResults = mapOf(offlineEnglish to TextToSpeech.ERROR),
                )
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        FakeTtsEngineCatalog(
                            engines = listOf(engineInfo("com.google.android.tts", "Google")),
                            defaultEngine = "com.google.android.tts",
                        ),
                )

            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            val result = deferred.await()

            assertTrue(result.hasUsableEngine)
            assertNotNull(result.handle)
            assertEquals(current, factory.instance.voice)
            result.handle?.release()
            Unit
        }

    @Test
    fun offlineFallbackSkipsVoicesThatAreNotInstalled() {
        val current = voice("current", Locale.US, quality = 300, networkRequired = true)
        val notInstalled =
            voice(
                "offline-high",
                Locale.CANADA,
                quality = 500,
                features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
            )
        val installed = voice("offline-low", Locale.UK, quality = 200)
        val applied = mutableListOf<Voice>()

        val resolution =
            applyAutomaticVoice(current, setOf(notInstalled, installed)) {
                applied.add(it)
                TextToSpeech.SUCCESS
            }

        assertSame(installed, applied.single())
        assertEquals(TtsVoiceKey("engine.a", "offline-low", "en-GB"), resolution.effectiveKey)
    }

    private fun engineInfo(
        name: String,
        label: String,
    ): TextToSpeech.EngineInfo =
        TextToSpeech.EngineInfo().apply {
            this.name = name
            this.label = label
        }

    private fun voice(
        name: String,
        locale: Locale,
        quality: Int,
        networkRequired: Boolean = false,
        features: Set<String> = emptySet(),
    ): Voice = Voice(name, locale, quality, 100, networkRequired, features)

    private class FakeTtsEngineCatalog(
        private val engines: List<TextToSpeech.EngineInfo>,
        private val defaultEngine: String? = null,
        // The fake can name the connected package. The real Android catalog returns null.
        private val connectedEngineForRequest: (String?) -> String? = { requested ->
            if (requested == null) defaultEngine else null
        },
    ) : TtsEngineCatalog {
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> = engines

        override fun defaultEnginePackage(tts: TextToSpeech): String? = defaultEngine

        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String? = connectedEngineForRequest(requestedPackage)
    }

    /** The construction hook drives cancellation before the resolver can publish its candidate. */
    private class ControllableTtsFactory(
        private val beforeReturn: () -> Unit = {},
    ) : TtsFactory {
        private var listener: TextToSpeech.OnInitListener? = null
        val instances = mutableListOf<TrackingTextToSpeech>()
        var creationCount: Int = 0
            private set

        /** Tracks the fixture engine before exercising the caller-controlled factory-return race. */
        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech {
            creationCount += 1
            this.listener = listener
            return TrackingTextToSpeech(context).also {
                instances.add(it)
                beforeReturn()
            }
        }

        fun completeInit(status: Int) {
            listener?.onInit(status)
        }
    }

    private class ImmediateStatusTtsFactory(
        private val status: Int,
    ) : TtsFactory {
        lateinit var instance: TrackingTextToSpeech

        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech {
            instance = TrackingTextToSpeech(context)
            listener.onInit(status)
            return instance
        }
    }

    private class TrackingTextToSpeech(
        context: Context,
    ) : TextToSpeech(context, {}) {
        var shutdownCount = 0
            private set

        override fun getVoices(): MutableSet<Voice> = mutableSetOf()

        override fun shutdown() {
            shutdownCount += 1
            super.shutdown()
        }
    }

    private class VoiceConfigurableTtsFactory(
        private val currentVoice: Voice,
        private val voices: Set<Voice>,
        private val setVoiceResults: Map<Voice, Int>,
    ) : TtsFactory {
        private var listener: TextToSpeech.OnInitListener? = null
        lateinit var instance: VoiceConfigurableTextToSpeech

        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech {
            this.listener = listener
            instance =
                VoiceConfigurableTextToSpeech(
                    context = context,
                    currentVoice = currentVoice,
                    availableVoices = voices,
                    setVoiceResults = setVoiceResults,
                )
            return instance
        }

        fun completeInit(status: Int) {
            listener?.onInit(status)
        }
    }

    private class VoiceConfigurableTextToSpeech(
        context: Context,
        currentVoice: Voice,
        private val availableVoices: Set<Voice>,
        private val setVoiceResults: Map<Voice, Int>,
    ) : TextToSpeech(context, {}) {
        private var activeVoice: Voice = currentVoice

        override fun getVoice(): Voice = activeVoice

        override fun getVoices(): MutableSet<Voice> = availableVoices.toMutableSet()

        override fun setVoice(voice: Voice?): Int {
            val result = setVoiceResults[voice] ?: TextToSpeech.SUCCESS
            if (result == TextToSpeech.SUCCESS && voice != null) {
                activeVoice = voice
            }
            return result
        }

        override fun setAudioAttributes(attributes: AudioAttributes?): Int = TextToSpeech.SUCCESS
    }
}

private fun applyAutomaticVoice(
    current: Voice,
    voices: Collection<Voice>,
    setVoice: (Voice) -> Int = { error("Unexpected voice selection: $it") },
): TtsVoiceResolution =
    TtsEngineResolver.applyResolvedVoice(
        enginePackage = "engine.a",
        locale = Locale.US,
        voices = voices,
        requestedKey = null,
        setVoice = setVoice,
        currentVoice = { current },
    )
