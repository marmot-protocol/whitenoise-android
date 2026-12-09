package dev.ipf.whitenoise.android.state

import android.content.ComponentName
import android.content.Context
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ConversationDictationPreferencesTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    /** Clears the dedicated preference file so persisted values cannot leak between cases. */
    @Before
    fun clearPreferences() {
        preferences().edit().clear().commit()
    }

    /** Verifies new installs default to explicit completion and non-sending draft insertion. */
    @Test
    fun defaultsToManualFinishAndPasteIntoDraft() {
        val state = ConversationDictationPreferences(context, preferences()).current()
        assertNull(state.finishAfterSilenceMillis)
        assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, state.silenceDeliveryMode)
        assertNull(state.recognitionServiceOverride)
        assertTrue(state.pauseOtherAudio)
    }

    /** External media policy is local, opt-out, and malformed legacy values restore the safe default. */
    @Test
    fun pauseOtherAudioPersistsAndMalformedValueDefaultsOn() {
        val original = ConversationDictationPreferences(context, preferences())
        original.setPauseOtherAudio(false)
        assertFalse(ConversationDictationPreferences(context, preferences()).current().pauseOtherAudio)
        preferences().edit().putString("pauseOtherAudio", "invalid").commit()
        assertTrue(ConversationDictationPreferences(context, preferences()).current().pauseOtherAudio)
    }

    /** Voice-message transcription starts unset so verified offline speech can supply the default. */
    @Test
    fun transcribeVoiceMessagesStartsUnsetAndAnExplicitChoicePersists() {
        val original = ConversationDictationPreferences(context, preferences())
        assertNull(original.current().transcribeVoiceMessages)
        original.setPauseOtherAudio(false)
        assertNull(ConversationDictationPreferences(context, preferences()).current().transcribeVoiceMessages)
        original.setTranscribeVoiceMessages(false)
        assertEquals(false, ConversationDictationPreferences(context, preferences()).current().transcribeVoiceMessages)
        original.setTranscribeVoiceMessages(true)
        assertEquals(true, ConversationDictationPreferences(context, preferences()).current().transcribeVoiceMessages)
        preferences().edit().putString("transcribeVoiceMessages", "invalid").commit()
        assertEquals(false, ConversationDictationPreferences(context, preferences()).current().transcribeVoiceMessages)
    }

    /** Verifies only supported endpointing values persist and send mode requires explicit selection. */
    @Test
    fun persistsOnlySupportedSilenceThresholdsAndExplicitSendMode() {
        val original = ConversationDictationPreferences(context, preferences())
        original.setFinishAfterSilenceMillis(5_000L)
        original.setSilenceDeliveryMode(ConversationDictationDeliveryMode.SendOnFinish)
        val restored = ConversationDictationPreferences(context, preferences())
        assertEquals(5_000L, restored.current().finishAfterSilenceMillis)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, restored.current().silenceDeliveryMode)
        restored.setFinishAfterSilenceMillis(2_000L)
        assertNull(restored.current().finishAfterSilenceMillis)
    }

    /** Keeps an explicit provider choice local and clears it for the System default option. */
    @Test
    fun persistsAndClearsRecognitionServiceOverride() {
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(
            android.content.pm.PackageInfo().apply {
                packageName = "org.offline"
                versionCode = 7
                applicationInfo =
                    android.content.pm
                        .ApplicationInfo()
                        .apply { packageName = "org.offline" }
            },
        )
        val selected = ComponentName("org.offline", "org.offline.Recognition")
        val original = ConversationDictationPreferences(context, preferences())
        original.setRecognitionServiceOverride(selected)
        assertEquals(
            selected,
            ConversationDictationPreferences(context, preferences()).current().recognitionServiceOverride,
        )
        original.setRecognitionServiceOverride(null)
        assertNull(ConversationDictationPreferences(context, preferences()).current().recognitionServiceOverride)
    }

    @Test
    fun rejectsVersionlessAndMalformedProviderRecords() {
        preferences().edit().putString("providerSelection", "{\"package\":\"org.offline\"}").commit()
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
        preferences().edit().putString("providerSelection", "broken").commit()
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
    }

    @Test
    fun exactActivitySelectionRoundTripsWithVersionAndSurfaces() {
        val choice =
            dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice(
                packageName = "org.offline",
                versionCode = 42,
                appName = "Offline",
                engineName = "Window",
                activity = ComponentName("org.offline", "org.offline.Window"),
            )
        val original = ConversationDictationPreferences(context, preferences())
        original.setProviderSelection(choice)
        assertEquals(choice, ConversationDictationPreferences(context, preferences()).current().providerSelection)
        original.setProviderSelection(null)
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
    }

    /** A version bump or a changed auxiliary surface keeps the saved choice; a removed provider clears it. */
    @Test
    fun reconcileKeepsSavedProviderAcrossUpdatesAndClearsRemovedOnes() {
        val service = ComponentName("org.speech", "org.speech.Service")
        val saved =
            dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice(
                packageName = "org.speech",
                versionCode = 1,
                appName = "Speech",
                engineName = "Engine",
                service = service,
                activity = ComponentName("org.speech", "org.speech.Window"),
            )
        val preferences = ConversationDictationPreferences(context, preferences())
        preferences.setProviderSelection(saved)
        val ime = ComponentName("org.speech", "org.speech.Ime")
        val updated = saved.copy(versionCode = 2, activity = null, keyboard = ime)

        assertEquals(updated, reconcileSavedDictationProvider(preferences, listOf(updated)))
        assertEquals(updated, preferences.current().providerSelection)

        val other = updated.copy(packageName = "org.other", service = ComponentName("org.other", "org.other.Service"))
        assertNull(reconcileSavedDictationProvider(preferences, listOf(other)))
        assertNull(preferences.current().providerSelection)
    }

    /** Returns the isolated backing store used by this preference contract test. */
    private fun preferences() = context.getSharedPreferences("dictation-test", Context.MODE_PRIVATE)
}
