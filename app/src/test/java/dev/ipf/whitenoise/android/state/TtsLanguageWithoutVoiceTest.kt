package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.CountingVoiceTextToSpeech
import dev.ipf.whitenoise.android.audio.tts.TtsEngineCatalog
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentNativeActions
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.speakTextAttachment
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * An engine with no voice for the device language is refused for that language before consent or binding, with a
 * notice naming the language, and every other language keeps the ordinary consent prompt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsLanguageWithoutVoiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences = context.getSharedPreferences("TtsLanguageWithoutVoiceTest", Context.MODE_PRIVATE)
    private val deviceLocale: Locale = Locale.getDefault()

    // The engine's catalogue holds a French voice only, so it has no voice for the (English) device language.
    private val playback = CountingVoiceTextToSpeech(Voice("French", Locale.FRANCE, 300, 100, false, emptySet()))
    private lateinit var appState: WhiteNoiseAppState

    /** Forgets saved consent and engine choices, then attaches the engine through the real resolver. */
    @Before
    fun setUp() {
        listOf(
            preferences.edit(),
            prefs(TtsEnginePreferences.PREFERENCES_NAME),
            prefs(TtsWarningPreferences.PREFERENCES_NAME),
        ).forEach { it.clear().commit() }
        appState = testAppState()
        val resolver =
            TtsEngineResolver(
                context,
                ttsFactory = TtsFactory { _, listener, _ -> playback.also { listener.onInit(TextToSpeech.SUCCESS) } },
                engineCatalog = VendorCatalog,
                bindableEngines = { setOf(ENGINE) },
            )
        appState.publishTtsResolution(runBlocking { resolver.resolve(ENGINE) })
    }

    /** Releases the engine connection the test attached. */
    @After
    fun tearDown() {
        val handle = appState.readAloud.attachedTtsHandle
        appState.publishTtsResolution(null)
        handle?.release()
    }

    /**
     * Repeated starts in the device language ask no consent and never set the language, so the adapter never retires
     * the connection: once queued work runs, the same connection is still attached.
     */
    @Test
    fun deviceLanguageStartsAreRefusedBeforeConsentAndBinding() {
        assertTrue("the engine itself still needs consent", appState.ttsEngineNeedsAcknowledgment())

        repeat(2) {
            assertTrue(confirmWithoutWaiting(deviceLocale))
            assertFalse(startMessageSpeech(deviceLocale))
            assertFalse(appState.speakAloud(listOf(entry()), deviceLocale))
        }

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("no language change reached the engine", 1L, playback.languageStarted.count)
        assertSame(playback, appState.readAloud.attachedTtsHandle?.textToSpeech)
        assertTrue(playback.spokenIds.isEmpty())
    }

    /** Speaking a text attachment in the device language names the language in its notice, not the generic failure. */
    @Test
    fun refusalShowsTheMissingVoiceNotice() {
        val actions = TextAttachmentNativeActions({ true }, null) {}
        val preview =
            TextAttachmentPreview(
                TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText),
                "Hello there.",
            )

        // A regression would wait on a consent prompt, so a deadline fails the test instead of hanging it.
        runBlocking {
            withTimeout(START_DEADLINE_MS) {
                appState.speakTextAttachment(preview, "sender", "Sender", "m1", 0, actions)
            }
        }
        actions.release()

        assertEquals("This engine has no voice for English", appState.toast?.title?.resolve(context))
        assertTrue(playback.spokenIds.isEmpty())
    }

    /** Another language keeps today's path: consent is asked, and the device-language notice no longer applies. */
    @Test
    fun otherLanguagesStillAskForConsent() =
        runBlocking {
            assertFalse(startMessageSpeech(deviceLocale))

            val answer =
                async(start = CoroutineStart.UNDISPATCHED) { appState.confirmTtsPlaybackTrust(Locale.FRENCH) { true } }
            val question = appState.ttsPlaybackTrust.pending
            assertNotNull(question)
            question?.respond(false)

            assertFalse(answer.await())
            assertFalse(startMessageSpeech(Locale.FRENCH))
            assertNotEquals(
                AppText.Resource(R.string.speech_engine_no_voice_for_language, listOf(Locale.FRENCH.displayLanguage)),
                appState.ttsStartFailureText(),
            )
            assertNull(appState.readAloud.ttsRefusedLanguageWithoutVoice)
        }

    /**
     * Asks consent for [locale] and returns its answer, failing at once if a prompt opened instead, so a regression
     * fails rather than waiting for an answer that never comes.
     */
    private fun confirmWithoutWaiting(locale: Locale): Boolean =
        runBlocking {
            val answer =
                async(start = CoroutineStart.UNDISPATCHED) { appState.confirmTtsPlaybackTrust(locale) { true } }
            val prompted = appState.ttsPlaybackTrust.pending
            prompted?.respond(false)
            assertNull("no consent prompt may open", prompted)
            answer.await()
        }

    /** Starts message read-aloud the way a bubble's Speak action does, with background preparation. */
    private fun startMessageSpeech(locale: Locale): Boolean =
        runBlocking {
            appState.speakAloudAutoRead("group-1", listOf(entry()), locale, backgroundPreparation = true)
        }

    /** One short message to read. */
    private fun entry() = TtsSpeakableEntry("sender", "Sender", "Hello there.", messageIdHex = "m1")

    /** An editor for the named app preferences. */
    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit()

    /** Builds a single-account app state backed by this test's private preferences. */
    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(DiscardedDrafts),
            accountIdHexResolver = { null },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = "account-a",
                        accountIdHex = "id-a",
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = "account-a",
            preferences = preferences,
        )

    private object DiscardedDrafts : DraftPersistence {
        /** Fixture drafts are never retained outside the test's transient AppState. */
        override fun read(): Map<String, String> = emptyMap()

        /** Deliberately persists nothing, keeping draft ownership outside this fixture. */
        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    /** One installed, non-local engine that Android reports as connected. */
    private object VendorCatalog : TtsEngineCatalog {
        /** Lists only [ENGINE]. */
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> =
            listOf(
                TextToSpeech.EngineInfo().apply {
                    name = ENGINE
                    label = "Vendor"
                },
            )

        /** Android's default is [ENGINE]. */
        override fun defaultEnginePackage(tts: TextToSpeech): String = ENGINE

        /** The connection is verified as [ENGINE]. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String = ENGINE
    }

    private companion object {
        const val ENGINE = "test.vendor.reader"
        const val START_DEADLINE_MS = 5_000L
    }
}
