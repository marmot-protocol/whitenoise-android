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
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPreferences() {
        preferences().edit().clear().commit()
    }

    @Test
    fun defaultsToManualFinishAndPasteIntoDraft() {
        val state = dictationPrefs().current()
        assertNull(state.finishAfterSilenceMillis)
        assertEquals(ConversationDictationDeliveryMode.PasteIntoDraft, state.silenceDeliveryMode)
        assertNull(state.recognitionServiceOverride)
        assertTrue(state.pauseOtherAudio)
    }

    @Test
    fun pauseOtherAudioPersistsAndMalformedValueDefaultsOn() {
        dictationPrefs().setPauseOtherAudio(false)
        assertFalse(dictationPrefs().current().pauseOtherAudio)
        putRaw("pauseOtherAudio", "invalid")
        assertTrue(dictationPrefs().current().pauseOtherAudio)
    }

    @Test
    fun transcribeVoiceMessagesStartsUnsetAndAnExplicitChoicePersists() {
        val original = dictationPrefs()
        assertNull(original.current().transcribeVoiceMessages)
        original.setPauseOtherAudio(false)
        assertNull(dictationPrefs().current().transcribeVoiceMessages)
        original.setTranscribeVoiceMessages(false)
        assertEquals(false, dictationPrefs().current().transcribeVoiceMessages)
        original.setTranscribeVoiceMessages(true)
        assertEquals(true, dictationPrefs().current().transcribeVoiceMessages)
        putRaw("transcribeVoiceMessages", "invalid")
        assertEquals(false, dictationPrefs().current().transcribeVoiceMessages)
    }

    @Test
    fun persistsOnlySupportedSilenceThresholdsAndExplicitSendMode() {
        val original = dictationPrefs()
        original.setFinishAfterSilenceMillis(5_000L)
        original.setSilenceDeliveryMode(ConversationDictationDeliveryMode.SendOnFinish)
        val restored = dictationPrefs()
        assertEquals(5_000L, restored.current().finishAfterSilenceMillis)
        assertEquals(ConversationDictationDeliveryMode.SendOnFinish, restored.current().silenceDeliveryMode)
        restored.setFinishAfterSilenceMillis(2_000L)
        assertNull(restored.current().finishAfterSilenceMillis)
    }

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
        val original = dictationPrefs()
        original.setRecognitionServiceOverride(selected)
        val restored = dictationPrefs().current()
        assertEquals(selected, restored.recognitionServiceOverride)
        assertEquals(expectedSigner, restored.providerSelection?.signerSha256)
        original.setRecognitionServiceOverride(null)
        assertNull(dictationPrefs().current().recognitionServiceOverride)
    }

    @Test
    fun rejectsVersionlessAndMalformedProviderRecords() {
        val blankSigner =
            """{"package":"org.offline","version":1,"appName":"A","engineName":"E",""" +
                """"service":"org.offline/org.offline.S","signerSha256":""}"""
        listOf("""{"package":"org.offline"}""", "broken", blankSigner).forEach { raw ->
            putRaw("providerSelection", raw)
            assertNull(dictationPrefs().current().providerSelection)
        }
    }

    @Test
    fun exactActivitySelectionRoundTripsWithVersionSurfacesAndSigner() {
        val choice =
            providerChoice(
                packageName = "org.offline",
                versionCode = 42,
                appName = "Offline",
                engineName = "Window",
                service = null,
                activity = ComponentName("org.offline", "org.offline.Window"),
                signerSha256 = "aa".repeat(32),
            )
        val original = dictationPrefs()
        original.setProviderSelection(choice)
        assertEquals(choice, dictationPrefs().current().providerSelection)
        original.setProviderSelection(null)
        assertNull(dictationPrefs().current().providerSelection)
    }

    @Test
    fun refusesToPersistProviderSelectionWithoutReadableSignerDigest() {
        val prefs = dictationPrefs()
        val digestless =
            providerChoice(
                "org.unsigned",
                1,
                "Unsigned",
                "Voice",
                ComponentName("org.unsigned", "org.unsigned.Svc"),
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
        prefs.setProviderSelection(digestless)
        assertEquals(valid, prefs.current().providerSelection)
    }

    @Test
    fun reconcileKeepsSavedProviderAcrossUpdatesAndClearsRemovedOnes() {
        val saved =
            providerChoice(
                "org.speech",
                1,
                "Speech",
                "Engine",
                ComponentName("org.speech", "org.speech.Service"),
                activity = ComponentName("org.speech", "org.speech.Window"),
                signerSha256 = "11".repeat(32),
            )
        val prefs = dictationPrefs().apply { setProviderSelection(saved) }
        val ime = ComponentName("org.speech", "org.speech.Ime")
        val updated = saved.copy(versionCode = 2, activity = null, keyboard = ime)
        assertEquals(updated, reconcileSavedDictationProvider(prefs, listOf(updated)))
        assertEquals(updated, prefs.current().providerSelection)

        val other = updated.copy(packageName = "org.other", service = ComponentName("org.other", "org.other.Service"))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(other)))
        assertNull(prefs.current().providerSelection)
    }

    @Test
    fun reconcileFailsClosedWhenProviderSignerChangesOrIsMissing() {
        val saved =
            providerChoice(
                "org.speech",
                1,
                "Speech",
                "Engine",
                ComponentName("org.speech", "org.speech.Service"),
                signerSha256 = "11".repeat(32),
            )
        val prefs = dictationPrefs().apply { setProviderSelection(saved) }
        val resigned = saved.copy(versionCode = 2, signerSha256 = "22".repeat(32))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(resigned)))
        assertNull(prefs.current().providerSelection)
        prefs.setProviderSelection(saved)
        assertNull(reconcileSavedDictationProvider(prefs, listOf(saved.copy(versionCode = 2, signerSha256 = null))))
        assertNull(prefs.current().providerSelection)
    }

    @Test
    fun reconcileMigratesLegacyProvidersWithReadableSignersAndFailsClosedOtherwise() {
        val legacyOfflineJson =
            """{"package":"$OFFLINE_SPEECH_TO_TEXT_PACKAGE","version":10,"appName":"Offline","engineName":"Voice",""" +
                """"service":"${offlineSpeechRecognitionService.flattenToString()}"}"""
        putRaw("providerSelection", legacyOfflineJson)
        val prefs = dictationPrefs()
        assertNull(prefs.current().providerSelection?.signerSha256)

        val verifiedChoice =
            providerChoice(
                OFFLINE_SPEECH_TO_TEXT_PACKAGE,
                11,
                "Offline",
                "Voice",
                offlineSpeechRecognitionService,
                offlineInstallation = SpeechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_SIGNER, 1L, 2L, 11L),
                signerSha256 = OFFLINE_SPEECH_TO_TEXT_SIGNER,
            )
        assertEquals(verifiedChoice, reconcileSavedDictationProvider(prefs, listOf(verifiedChoice)))
        assertEquals(OFFLINE_SPEECH_TO_TEXT_SIGNER, prefs.current().providerSelection?.signerSha256)

        putRaw("providerSelection", legacyOfflineJson)
        val unverifiedOffline = verifiedChoice.copy(offlineInstallation = null, signerSha256 = "99".repeat(32))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(unverifiedOffline)))
        assertNull(prefs.current().providerSelection)

        val legacyThirdPartyJson =
            """{"package":"org.thirdparty","version":1,"appName":"Third","engineName":"Voice",""" +
                """"service":"org.thirdparty/org.thirdparty.Svc"}"""
        putRaw("providerSelection", legacyThirdPartyJson)
        val thirdPartyChoice =
            providerChoice(
                "org.thirdparty",
                1,
                "Third",
                "Voice",
                ComponentName("org.thirdparty", "org.thirdparty.Svc"),
                signerSha256 = "33".repeat(32),
            )
        assertEquals(thirdPartyChoice, reconcileSavedDictationProvider(prefs, listOf(thirdPartyChoice)))
        assertEquals("33".repeat(32), prefs.current().providerSelection?.signerSha256)

        val resignedThirdParty = thirdPartyChoice.copy(versionCode = 2, signerSha256 = "44".repeat(32))
        assertNull(reconcileSavedDictationProvider(prefs, listOf(resignedThirdParty)))
        assertNull(prefs.current().providerSelection)

        putRaw("providerSelection", legacyThirdPartyJson)
        assertNull(reconcileSavedDictationProvider(prefs, listOf(thirdPartyChoice.copy(signerSha256 = null))))
        assertNull(prefs.current().providerSelection)
    }

    private fun dictationPrefs() = ConversationDictationPreferences(context, preferences())

    private fun putRaw(
        key: String,
        value: String,
    ) {
        preferences().edit().putString(key, value).commit()
    }

    private fun providerChoice(
        packageName: String,
        versionCode: Long,
        appName: String,
        engineName: String,
        service: ComponentName? = null,
        activity: ComponentName? = null,
        offlineInstallation: SpeechProviderInstallation? = null,
        signerSha256: String? = null,
    ) = ConversationDictationProviderChoice(
        packageName = packageName,
        versionCode = versionCode,
        appName = appName,
        engineName = engineName,
        service = service,
        activity = activity,
        offlineInstallation = offlineInstallation,
        signerSha256 = signerSha256,
    )

    private fun preferences() = context.getSharedPreferences("dictation-test", Context.MODE_PRIVATE)
}
