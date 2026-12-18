package dev.ipf.whitenoise.android.state

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationProviderChoice
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_PACKAGE
import dev.ipf.whitenoise.android.audio.OFFLINE_SPEECH_TO_TEXT_SIGNER
import dev.ipf.whitenoise.android.audio.SpeechProviderInstallation
import dev.ipf.whitenoise.android.audio.offlineSpeechRecognitionService
import dev.ipf.whitenoise.android.audio.speechProviderInstallation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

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

    /** Keeps an explicit provider choice local with its signing digest and clears it for System default. */
    @Test
    fun persistsAndClearsRecognitionServiceOverride() {
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = "org.offline"
                versionCode = 7
                applicationInfo = ApplicationInfo().apply { packageName = "org.offline" }
                signingInfo =
                    SigningInfo().also {
                        shadowOf(it).setSignatures(arrayOf(Signature(byteArrayOf(1, 2, 3))))
                    }
            },
        )
        val expectedSigner = context.packageManager.speechProviderInstallation("org.offline")?.signer
        val selected = ComponentName("org.offline", "org.offline.Recognition")
        val original = ConversationDictationPreferences(context, preferences())
        original.setRecognitionServiceOverride(selected)
        val restored = ConversationDictationPreferences(context, preferences()).current()
        assertEquals(selected, restored.recognitionServiceOverride)
        assertEquals(expectedSigner, restored.providerSelection?.signerSha256)
        original.setRecognitionServiceOverride(null)
        assertNull(ConversationDictationPreferences(context, preferences()).current().recognitionServiceOverride)
    }

    @Test
    fun rejectsVersionlessAndMalformedProviderRecords() {
        preferences().edit().putString("providerSelection", "{\"package\":\"org.offline\"}").commit()
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
        preferences().edit().putString("providerSelection", "broken").commit()
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
        val blankSigner =
            """{"package":"org.offline","version":1,"appName":"A","engineName":"E","service":"org.offline/org.offline.S","signerSha256":""}"""
        preferences().edit().putString("providerSelection", blankSigner).commit()
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
    }

    @Test
    fun exactActivitySelectionRoundTripsWithVersionSurfacesAndSigner() {
        val choice =
            ConversationDictationProviderChoice(
                packageName = "org.offline",
                versionCode = 42,
                appName = "Offline",
                engineName = "Window",
                activity = ComponentName("org.offline", "org.offline.Window"),
                signerSha256 = "aa".repeat(32),
            )
        val original = ConversationDictationPreferences(context, preferences())
        original.setProviderSelection(choice)
        assertEquals(choice, ConversationDictationPreferences(context, preferences()).current().providerSelection)
        original.setProviderSelection(null)
        assertNull(ConversationDictationPreferences(context, preferences()).current().providerSelection)
    }

    /** Non-null choices without a readable single signer digest are refused rather than persisted. */
    @Test
    fun refusesToPersistProviderSelectionWithoutReadableSignerDigest() {
        val prefs = ConversationDictationPreferences(context, preferences())
        val digestless =
            ConversationDictationProviderChoice(
                packageName = "org.unsigned",
                versionCode = 1,
                appName = "Unsigned",
                engineName = "Voice",
                service = ComponentName("org.unsigned", "org.unsigned.Svc"),
                signerSha256 = null,
            )
        prefs.setProviderSelection(digestless)
        assertNull(prefs.current().providerSelection)

        prefs.setProviderSelection(digestless.copy(signerSha256 = "   "))
        assertNull(prefs.current().providerSelection)

        val valid =
            digestless.copy(
                packageName = "org.signed",
                service = ComponentName("org.signed", "org.signed.Svc"),
                signerSha256 = "aa".repeat(32),
            )
        prefs.setProviderSelection(valid)
        assertEquals(valid, prefs.current().providerSelection)

        // Refusing a digestless choice preserves the existing valid selection.
        prefs.setProviderSelection(digestless)
        assertEquals(valid, prefs.current().providerSelection)
    }

    /** A version bump or changed auxiliary surface with the same signer keeps the choice; removal clears it. */
    @Test
    fun reconcileKeepsSavedProviderAcrossUpdatesAndClearsRemovedOnes() {
        val service = ComponentName("org.speech", "org.speech.Service")
        val saved =
            ConversationDictationProviderChoice(
                packageName = "org.speech",
                versionCode = 1,
                appName = "Speech",
                engineName = "Engine",
                service = service,
                activity = ComponentName("org.speech", "org.speech.Window"),
                signerSha256 = "11".repeat(32),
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

    /** A re-signed replacement or unreadable signer fails closed and clears the saved provider selection. */
    @Test
    fun reconcileFailsClosedWhenProviderSignerChangesOrIsMissing() {
        val service = ComponentName("org.speech", "org.speech.Service")
        val saved =
            ConversationDictationProviderChoice(
                packageName = "org.speech",
                versionCode = 1,
                appName = "Speech",
                engineName = "Engine",
                service = service,
                signerSha256 = "11".repeat(32),
            )
        val prefs = ConversationDictationPreferences(context, preferences())
        prefs.setProviderSelection(saved)

        val resigned = saved.copy(versionCode = 2, signerSha256 = "22".repeat(32))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(resigned)))
        assertNull(prefs.current().providerSelection)

        prefs.setProviderSelection(saved)
        val unsigned = saved.copy(versionCode = 2, signerSha256 = null)
        assertNull(reconcileSavedDictationProvider(prefs, listOf(unsigned)))
        assertNull(prefs.current().providerSelection)
    }

    /**
     * Legacy pre-digest preferences pin their installed signer once on upgrade for verified Offline
     * Speech to Text and installed third-party providers, while failing closed for unverified
     * `app.offlinespeechtotext` or unreadable certificates.
     */
    @Test
    fun reconcileMigratesLegacyProvidersWithReadableSignersAndFailsClosedOtherwise() {
        val legacyOfflineJson =
            """{"package":"$OFFLINE_SPEECH_TO_TEXT_PACKAGE","version":10,"appName":"Offline","engineName":"Voice","service":"${offlineSpeechRecognitionService.flattenToString()}"}"""
        preferences().edit().putString("providerSelection", legacyOfflineJson).commit()
        val prefs = ConversationDictationPreferences(context, preferences())
        assertNull(prefs.current().providerSelection?.signerSha256)

        val verifiedChoice =
            ConversationDictationProviderChoice(
                packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
                versionCode = 11,
                appName = "Offline",
                engineName = "Voice",
                service = offlineSpeechRecognitionService,
                offlineInstallation = SpeechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_SIGNER, 1L, 2L, 11L),
                signerSha256 = OFFLINE_SPEECH_TO_TEXT_SIGNER,
            )
        assertEquals(verifiedChoice, reconcileSavedDictationProvider(prefs, listOf(verifiedChoice)))
        assertEquals(OFFLINE_SPEECH_TO_TEXT_SIGNER, prefs.current().providerSelection?.signerSha256)

        // Legacy unverified app.offlinespeechtotext fails closed and clears the preference.
        preferences().edit().putString("providerSelection", legacyOfflineJson).commit()
        val unverifiedOffline =
            ConversationDictationProviderChoice(
                packageName = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
                versionCode = 11,
                appName = "Offline",
                engineName = "Voice",
                service = offlineSpeechRecognitionService,
                offlineInstallation = null,
                signerSha256 = "99".repeat(32),
            )
        assertNull(reconcileSavedDictationProvider(prefs, listOf(unverifiedOffline)))
        assertNull(prefs.current().providerSelection)

        // Legacy third-party provider with a readable signer migrates once (TOFU) and pins its signer.
        val legacyThirdPartyJson =
            """{"package":"org.thirdparty","version":1,"appName":"Third","engineName":"Voice","service":"org.thirdparty/org.thirdparty.Svc"}"""
        preferences().edit().putString("providerSelection", legacyThirdPartyJson).commit()
        val thirdPartyChoice =
            ConversationDictationProviderChoice(
                packageName = "org.thirdparty",
                versionCode = 1,
                appName = "Third",
                engineName = "Voice",
                service = ComponentName("org.thirdparty", "org.thirdparty.Svc"),
                signerSha256 = "33".repeat(32),
            )
        assertEquals(thirdPartyChoice, reconcileSavedDictationProvider(prefs, listOf(thirdPartyChoice)))
        assertEquals("33".repeat(32), prefs.current().providerSelection?.signerSha256)

        // Once pinned, a subsequent re-signing of the migrated third-party provider fails closed.
        val resignedThirdParty = thirdPartyChoice.copy(versionCode = 2, signerSha256 = "44".repeat(32))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(resignedThirdParty)))
        assertNull(prefs.current().providerSelection)

        // Legacy third-party provider without a readable signer fails closed and clears the preference.
        preferences().edit().putString("providerSelection", legacyThirdPartyJson).commit()
        val unreadableSigner = thirdPartyChoice.copy(signerSha256 = null)
        assertNull(reconcileSavedDictationProvider(prefs, listOf(unreadableSigner)))
        assertNull(prefs.current().providerSelection)
    }

    /** Returns the isolated backing store used by this preference contract test. */
    private fun preferences() = context.getSharedPreferences("dictation-test", Context.MODE_PRIVATE)
}
