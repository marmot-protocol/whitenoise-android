package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Selecting a capable service must not replace continuous capture with its microphone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCallerAudioRoutingCoverageTest : ConversationDictationControllerHarness() {
    private val integrated =
        ConversationDictationCallerAudioProvider(
            offlineSpeechRecognitionService,
            61L,
            verifiedOffline = true,
        )
    private val other =
        ConversationDictationCallerAudioProvider(ComponentName("org.example.speech", "org.example.speech.Service"), 1L)

    @Test
    fun selectedIntegratedProviderKeepsContinuousAudioWithoutAProbe() {
        listOf(false, true).forEach { canRecord ->
            assertEquals(
                ConversationDictationCallerAudioRequirement.Supported,
                requirement(integrated, canRecord),
            )
        }
    }

    @Test
    fun selectedProviderWithAnExactBuildVerdictAlsoKeepsContinuousAudio() {
        assertEquals(
            ConversationDictationCallerAudioRequirement.Supported,
            requirement(other, canRecord = true, recorded = ConversationDictationCallerAudioRequirement.Supported),
        )
        assertEquals(
            ConversationDictationCallerAudioRequirement.NotNeeded,
            requirement(other.copy(versionCode = 2L), true),
        )
    }

    @Test
    fun selectedUnknownAndUnsupportedProvidersKeepTheirOwnMicrophone() {
        listOf(
            ConversationDictationCallerAudioRequirement.Unknown,
            ConversationDictationCallerAudioRequirement.Unsupported,
        ).forEach {
            assertEquals(ConversationDictationCallerAudioRequirement.NotNeeded, requirement(other, true, it))
        }
        // The service contract is stronger evidence than an old failed descriptor probe.
        assertEquals(
            ConversationDictationCallerAudioRequirement.Supported,
            requirement(integrated, true, ConversationDictationCallerAudioRequirement.Unsupported),
        )
    }

    @Test
    fun compatibilityContractRequiresVerifiedServiceAndMinimumVersion() {
        listOf(
            integrated.copy(versionCode = 60L),
            integrated.copy(verifiedOffline = false),
            integrated.copy(component = ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "org.example.OtherService")),
            other,
        ).forEach {
            assertEquals(ConversationDictationCallerAudioRequirement.NotNeeded, requirement(it, true))
            assertEquals(ConversationDictationCallerAudioRequirement.Unknown, requirement(it, false))
        }
    }

    @Test
    fun oldAndroidRetainsNativeCaptureAndCannotSupplyAudio() {
        assertEquals(
            ConversationDictationCallerAudioRequirement.NotNeeded,
            requirement(integrated, true, supported = false),
        )
        assertEquals(
            ConversationDictationCallerAudioRequirement.Unsupported,
            requirement(integrated, false, supported = false),
        )
        assertEquals(ConversationDictationCallerAudioRequirement.Unknown, requirement(null, true))
    }

    /** Real queued PCM captured during decoding survives the next generation without a media restart. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun continuousCallerAudioKeepsSpeechCapturedDuringProviderDecoding() =
        runTest {
            val events = mutableListOf<String>()
            val buffer = ConversationDictationAudioChunkBuffer(1L, chunkBytes = 8, maxBufferedBytes = 24)
            assertTrue(buffer.append(ByteArray(8) { 1 }, 8, hasSpeech = true))
            val platform =
                FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported).apply {
                    audioBuffer = buffer
                    pendingCallerAudio = true
                    sessionCallerAudioOwnedOverride = true
                }
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = platform,
                    targetValidationScope = this,
                    onBeforeRecognition = { events += "pause" },
                    onAfterAudioCapture = { events += "resume" },
                )
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            platform.listener.onReady()
            f.scheduler.advanceBy(18_000L)
            platform.listener.onEndOfSpeech()
            assertTrue(buffer.append(ByteArray(8) { 2 }, 8, hasSpeech = true))
            f.scheduler.advanceBy(12_000L)
            assertEquals(listOf("pause"), events)
            assertTrue(f.controller.ownsMicrophone)
            platform.listener.onResult("first phrase")
            f.scheduler.runDelay(500L)
            platform.listener.onReady()
            assertEquals(2, platform.claimedChunks.size)
            assertTrue(
                platform.claimedChunks
                    .last()
                    .pcm
                    .all { it == 2.toByte() },
            )
            assertEquals(listOf("pause"), events)
            buffer.finish()
            f.controller.paste()
            platform.listener.onResult("second phrase")
            advanceUntilIdle()
            assertEquals("first phrase second phrase", f.drafts.getValue(key()).text)
            assertEquals(listOf("pause", "resume"), events)
            assertTrue(f.controller.state is ConversationDictationState.Idle)
            assertFalse(buffer.hasPending)
        }

    /** The setting describes dictation inside White Noise, because a provider with its own screen never reads it. */
    @Test
    fun aProviderWithItsOwnScreenPausesNothingWhetherTheSettingIsOnOrOff() {
        for (pauseOtherAudio in listOf(true, false)) {
            val pauses = mutableListOf<Boolean>()
            val f =
                fixture(
                    draft = TextFieldValue(""),
                    platform = FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Unsupported),
                    pauseOtherAudio = { pauseOtherAudio },
                    onBeforeRecognition = { pauses += it.pauseOtherAudio },
                )
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            assertTrue(f.controller.beginProviderActivityLaunch(f.controller.providerActivityRequestId))
            f.controller.onProviderActivityResult("provider words")

            assertEquals("the words arrive", "provider words", f.drafts.getValue(key()).text)
            assertEquals("setting on=$pauseOtherAudio", emptyList<Boolean>(), pauses)
        }
    }

    @Test
    fun captureRoutingUsesEstablishedSupportEvenWhenTheProviderCanRecord() {
        assertTrue(conversationDictationUsesCallerAudio(true, true, requirement(integrated, true)))
        assertTrue(
            conversationDictationUsesCallerAudio(
                true,
                true,
                requirement(other, true, ConversationDictationCallerAudioRequirement.Supported),
            ),
        )
        assertFalse(conversationDictationUsesCallerAudio(true, true, requirement(other, true)))
        assertFalse(
            conversationDictationUsesCallerAudio(true, true, requirement(integrated.copy(versionCode = 60L), true)),
        )
        assertFalse(conversationDictationUsesCallerAudio(true, false, requirement(integrated, true, supported = false)))
        assertTrue(conversationDictationUsesCallerAudio(false, true, requirement(other, false)))
    }

    private fun requirement(
        provider: ConversationDictationCallerAudioProvider?,
        canRecord: Boolean,
        recorded: ConversationDictationCallerAudioRequirement = ConversationDictationCallerAudioRequirement.Unknown,
        supported: Boolean = true,
    ) = conversationDictationKnownCallerAudioRequirement(provider, supported, canRecord, recorded)
}
