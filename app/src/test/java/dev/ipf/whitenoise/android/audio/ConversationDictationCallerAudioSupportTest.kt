package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioSupportTest {
    @Test
    fun anEmptyUtteranceThatReachedTheEngineMeansTheDescriptorWasRead() =
        assertProbeClassifies(
            ConversationDictationCallerAudioRequirement.Supported,
            null,
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
        )

    @Test
    fun aRefusedSessionMeansTheProviderReachedForTheMicrophoneInstead() =
        assertProbeClassifies(
            ConversationDictationCallerAudioRequirement.Unsupported,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_CLIENT,
        )

    @Test
    fun anEngineThatFailedForItsOwnReasonsSaysNothingAboutTheDescriptor() =
        assertProbeClassifies(
            ConversationDictationCallerAudioRequirement.Unknown,
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
        )

    @Test
    fun onlyAnEstablishedRefusalBlocksInAppCapture() {
        assertTrue(ConversationDictationCallerAudioRequirement.NotNeeded.allowsInAppCapture)
        assertTrue(ConversationDictationCallerAudioRequirement.Supported.allowsInAppCapture)
        assertTrue(ConversationDictationCallerAudioRequirement.Unknown.allowsInAppCapture)
        assertFalse(ConversationDictationCallerAudioRequirement.Unsupported.allowsInAppCapture)
    }

    @Test
    fun aRecordedAnswerBelongsToTheExactProviderBuildThatGaveIt() {
        val verdicts = verdicts(mutableMapOf())
        verdicts.record(PROVIDER, 19L, ConversationDictationCallerAudioRequirement.Unsupported)

        assertEquals(ConversationDictationCallerAudioRequirement.Unsupported, verdicts.recorded(PROVIDER, 19L))
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, verdicts.recorded(PROVIDER, 20L))
        assertEquals(
            ConversationDictationCallerAudioRequirement.Unknown,
            verdicts.recorded(ComponentName("org.other.provider", "org.other.provider.Engine"), 19L),
        )
    }

    @Test
    fun theCacheKeyCarriesBothTheProviderPackageAndItsVersion() {
        val store = mutableMapOf<String, String>()
        verdicts(store).record(PROVIDER, 19L, ConversationDictationCallerAudioRequirement.Supported)
        val key = "caller_audio_support_component:${PROVIDER.flattenToString()}:19"
        assertEquals(setOf(key), store.keys)
        assertEquals("supported", store.getValue(key))
    }

    @Test
    fun anInconclusiveProbeRecordsNothingSoItIsAskedAgain() {
        val store = mutableMapOf<String, String>()
        val verdicts = verdicts(store)
        verdicts.record(PROVIDER, 19L, ConversationDictationCallerAudioRequirement.Unknown)
        verdicts.record(PROVIDER, 19L, ConversationDictationCallerAudioRequirement.NotNeeded)

        assertTrue(store.isEmpty())
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, verdicts.recorded(PROVIDER, 19L))
    }

    @Test
    fun anUnrecognizedStoredValueIsTreatedAsUnestablished() {
        val store = mutableMapOf("caller_audio_support_component:${PROVIDER.flattenToString()}:19" to "maybe")
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, verdicts(store).recorded(PROVIDER, 19L))
    }

    @Test
    fun packageResidueAndAnotherEngineNeverEstablishSupport() {
        val verdicts = verdicts(mutableMapOf("caller_audio_support:org.offline.provider:19" to "supported"))
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, verdicts.recorded(PROVIDER, 19))
        verdicts.record(PROVIDER, 19, ConversationDictationCallerAudioRequirement.Supported)
        assertEquals(
            ConversationDictationCallerAudioRequirement.Unknown,
            verdicts.recorded(ComponentName(PROVIDER.packageName, "org.offline.provider.Other"), 19),
        )
    }

    private fun assertProbeClassifies(
        expected: ConversationDictationCallerAudioRequirement,
        vararg codes: Int?,
    ) {
        codes.forEach { code ->
            assertEquals("code=$code", expected, conversationDictationClassifyCallerAudioProbe(code))
        }
    }

    private fun verdicts(store: MutableMap<String, String>): ConversationDictationCallerAudioVerdicts =
        ConversationDictationCallerAudioVerdicts(read = store::get, write = { k, v -> store[k] = v })

    private companion object {
        val PROVIDER = ComponentName("org.offline.provider", "org.offline.provider.Engine")
    }
}
