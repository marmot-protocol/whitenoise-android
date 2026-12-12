package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.time.Duration

/** Covers how installed state and recorded verdicts decide which dictation surface can capture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioRequirementTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val platform = AndroidConversationDictationPlatform(context)

    @Test
    fun aSystemSelectedRecognizerOpensTheMicrophoneItselfSoCallerAudioNeverApplies() {
        installProvider()
        record("unsupported")
        Settings.Secure.putString(
            context.contentResolver,
            VOICE_RECOGNITION_SERVICE_SETTING,
            "$PROVIDER/$PROVIDER.Recognition",
        )
        assertEquals(ConversationDictationCallerAudioRequirement.NotNeeded, platform.callerAudioRequirement())
    }

    @Test
    fun aPreinstalledRecognizerSkipsTheProbeEvenWithoutASystemSelection() {
        installProvider(system = true)
        record("unsupported")
        assertRequirementAndProbe(ConversationDictationCallerAudioRequirement.NotNeeded)
    }

    @Test
    fun anUnaskedProviderBuildLeavesTheAnswerUnestablished() {
        installProvider()
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, platform.callerAudioRequirement())
    }

    @Test
    fun aRecordedSupportedAnswerKeepsTheInAppControlsWithoutAskingAgain() {
        installProvider()
        record("supported")
        assertRequirementAndProbe(ConversationDictationCallerAudioRequirement.Supported)
    }

    @Test
    fun aRecordedRefusalRoutesToTheProvidersOwnRecognitionUi() {
        installProvider()
        record("unsupported")
        assertRequirementAndProbe(ConversationDictationCallerAudioRequirement.Unsupported)
    }

    @Test
    fun aProviderVersionThatCannotBeReadStaysUnknownAndPersistsNoVerdict() {
        context.installTestRecognitionService(packageName = PROVIDER, installPackage = false)
        assertRequirementAndProbe(ConversationDictationCallerAudioRequirement.Unknown)
        assertTrue(recordedKeys().isEmpty())
    }

    @Test
    fun noInstalledProviderStaysUnknownAndPersistsNoVerdict() {
        assertRequirementAndProbe(ConversationDictationCallerAudioRequirement.Unknown)
        assertTrue(recordedKeys().isEmpty())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun beforeTiramisuThereAreNoCallerAudioExtrasSoOnlyProviderUiCanCapture() {
        installProvider()
        assertEquals(ConversationDictationCallerAudioRequirement.Unsupported, platform.callerAudioRequirement())
    }

    @Test
    fun aProviderThatReadsTheEmptyDescriptorAnswersSupportedAndIsAskedOnlyOnce() {
        val (handle, answers) = startProbe()
        answerProbe(SpeechRecognizer.ERROR_NO_MATCH)

        assertEquals(listOf(ConversationDictationCallerAudioRequirement.Supported), answers)
        assertEquals(
            setOf("caller_audio_support_component:$PROVIDER/$PROVIDER.Recognition:$VERSION_CODE"),
            recordedKeys(),
        )
        handle.cancel()
        shadowOf(context.mainLooper).idle()
        assertEquals(ConversationDictationCallerAudioRequirement.Supported, platform.callerAudioRequirement())
        assertEquals(listOf(ConversationDictationCallerAudioRequirement.Supported), answers)
    }

    @Test
    fun aProbeCancelledBeforeItsAnswerReportsNothingAndRecordsNoVerdict() {
        val (handle, answers) = startProbe()
        handle.cancel()
        answerProbe(SpeechRecognizer.ERROR_CLIENT)
        assertTrue(answers.isEmpty())
        assertTrue(recordedKeys().isEmpty())
    }

    @Test
    fun cancellingAfterTheTerminalAnswerBeforeDeliveryDoesNotCacheOrCallback() {
        val (handle, answers) = startProbe()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            .triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        handle.cancel()
        shadowOf(context.mainLooper).idle()
        assertTrue(answers.isEmpty())
        assertTrue(recordedKeys().isEmpty())
    }

    @Test
    fun aProviderUpgradeBeforeDeliveryInvalidatesTheProbeAnswer() {
        val (handle, answers) = startProbe()
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            .triggerOnError(SpeechRecognizer.ERROR_CLIENT)
        val packageInfo = context.packageManager.getPackageInfo(PROVIDER, PackageManager.GET_SIGNING_CERTIFICATES)
        packageInfo.longVersionCode = VERSION_CODE + 1
        shadowOf(context.packageManager).installPackage(packageInfo)
        shadowOf(context.mainLooper).idle()

        assertEquals(listOf(ConversationDictationCallerAudioRequirement.Unknown), answers)
        assertTrue(recordedKeys().isEmpty())
        handle.cancel()
    }

    @Test
    fun aProbeTimeoutIsUnknownAndCannotBeReplacedByALateTerminalAnswer() {
        val (handle, answers) = startProbe()
        val recognizer = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        shadowOf(context.mainLooper).idleFor(Duration.ofSeconds(5))
        shadowOf(recognizer).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        shadowOf(context.mainLooper).idle()

        assertEquals(listOf(ConversationDictationCallerAudioRequirement.Unknown), answers)
        assertTrue(recordedKeys().isEmpty())
        handle.cancel()
    }

    private data class ActiveProbe(
        val handle: ConversationDictationTimeoutHandle,
        val answers: MutableList<ConversationDictationCallerAudioRequirement>,
    )

    private fun startProbe(): ActiveProbe {
        installProvider()
        val answers = mutableListOf<ConversationDictationCallerAudioRequirement>()
        val handle = platform.probeCallerAudioSupport { answers += it }
        shadowOf(context.mainLooper).idle()
        return ActiveProbe(handle, answers)
    }

    private fun assertRequirementAndProbe(expected: ConversationDictationCallerAudioRequirement) {
        assertEquals(expected, platform.callerAudioRequirement())
        assertEquals(listOf(expected), probeAnswers())
    }

    /** Delivers one terminal provider answer to the running probe and drains the main looper. */
    private fun answerProbe(errorCode: Int) {
        shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(errorCode)
        shadowOf(context.mainLooper).idle()
    }

    /** Collects every answer one probe reports, so a double callback is visible. */
    private fun probeAnswers(): List<ConversationDictationCallerAudioRequirement> {
        val answers = mutableListOf<ConversationDictationCallerAudioRequirement>()
        val handle = platform.probeCallerAudioSupport { answers += it }
        shadowOf(context.mainLooper).idle()
        handle.cancel()
        return answers
    }

    private fun record(value: String) {
        preferences()
            .edit()
            .putString("caller_audio_support_component:$PROVIDER/$PROVIDER.Recognition:$VERSION_CODE", value)
            .apply()
    }

    private fun recordedKeys(): Set<String> =
        preferences()
            .all.keys
            .filter { it.startsWith("caller_audio_support_component:") }
            .toSet()

    private fun preferences() = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)

    private fun installProvider(system: Boolean = false) {
        context.installTestRecognitionService(packageName = PROVIDER, systemApp = system)
    }

    private companion object {
        const val PROVIDER = "org.offline"
        const val VERSION_CODE = 7L
    }
}
