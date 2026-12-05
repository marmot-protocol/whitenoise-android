package dev.ipf.whitenoise.android.state

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsEngineInfo
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsStartFailure
import dev.ipf.whitenoise.android.ui.settings.settingsSearchEligibilitySnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsStartFailureMessageTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences = context.getSharedPreferences("TtsStartFailureMessageTest", Context.MODE_PRIVATE)

    /** Clears the saved engine choice so each test resolves engines from its own published catalogue. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
        context
            .getSharedPreferences(TtsEnginePreferences.PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    /** Searching for a speech setting can open its screen without discovering engines in the search snapshot. */
    @Test
    fun unresolvedSpeechSettingsRemainSearchable() {
        val appState = testAppState()
        val eligibility = settingsSearchEligibilitySnapshot(appState, pushAvailable = false)
        assertFalse(appState.ttsDiscoveryComplete)
        assertFalse("TextToSpeech.engine" in eligibility.hiddenIds)
        assertFalse("TextToSpeech.voice" in eligibility.hiddenIds)
    }

    /** With several engines and none chosen, Speak stays offered and its refusal asks for an engine. */
    @Test
    fun unresolvedEngineChoiceAsksForAnEngine() {
        val appState = testAppState()
        publishEngines(appState, VENDOR_A, VENDOR_B)

        assertTrue(appState.ttsCanOfferPlayback)
        assertFalse(startMessageSpeech(appState, "Hello there."))
        assertEquals(TtsStartFailure.EngineUnavailable, appState.ttsController.lastStartFailure)
        assertEquals(R.string.speech_choose_engine, appState.ttsStartFailureMessage())
    }

    /** A resolved engine whose connection is not attached keeps the generic failure, since choosing would not help. */
    @Test
    fun resolvedEngineWithoutConnectionKeepsTheGenericFailure() {
        val appState = testAppState()
        publishEngines(appState, VENDOR_A)

        assertFalse(startMessageSpeech(appState, "Hello there."))
        assertEquals(TtsStartFailure.EngineUnavailable, appState.ttsController.lastStartFailure)
        assertEquals(R.string.tts_bar_error, appState.ttsStartFailureMessage())
    }

    /** Only a missing engine asks for a choice: other refusals keep the generic failure while none is chosen. */
    @Test
    fun otherRefusalsKeepTheGenericFailure() {
        val appState = testAppState()
        publishEngines(appState, VENDOR_A, VENDOR_B)
        appState.ttsController.attachEngine(FakeSessionEngine())

        assertFalse(appState.ttsController.speak(emptyList(), Locale.US))
        assertEquals(TtsStartFailure.EmptyContent, appState.ttsController.lastStartFailure)
        assertEquals(R.string.tts_bar_error, appState.ttsStartFailureMessage())
    }

    /** Starts message read-aloud the way a bubble's Speak action does, with background preparation. */
    private fun startMessageSpeech(
        appState: WhiteNoiseAppState,
        text: String,
    ): Boolean =
        runBlocking {
            appState.speakAloudAutoRead(
                "group-1",
                listOf(TtsSpeakableEntry("sender", "Sender", text, messageIdHex = "m1")),
                Locale.US,
                backgroundPreparation = true,
            )
        }

    /** Publishes a finished discovery of [engines] with the first as Android's default and no attached connection. */
    private fun publishEngines(
        appState: WhiteNoiseAppState,
        vararg engines: TtsEngineInfo,
    ) {
        appState.publishTtsResolution(
            TtsResolutionResult(
                status = TextToSpeech.SUCCESS,
                engines = engines.toList(),
                defaultEnginePackage = engines.first().packageName,
                handle = null,
            ),
        )
    }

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

    private companion object {
        val VENDOR_A = TtsEngineInfo("test.vendor.a", "Vendor A", EngineTrust.Unknown)
        val VENDOR_B = TtsEngineInfo("test.vendor.b", "Vendor B", EngineTrust.Unknown)
    }
}
