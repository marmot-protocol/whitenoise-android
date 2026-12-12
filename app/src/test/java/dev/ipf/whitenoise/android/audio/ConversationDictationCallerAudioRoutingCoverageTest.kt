package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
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
    private val integrated = ConversationDictationCallerAudioProvider(offlineSpeechRecognitionService, 61L, true)
    private val other =
        ConversationDictationCallerAudioProvider(ComponentName("org.example.speech", "org.example.speech.Service"), 1L)

    @Test
    fun selectedIntegratedProviderKeepsContinuousAudioWithoutAProbe() {
        listOf(false, true).forEach { canRecord ->
            assertEquals(ConversationDictationCallerAudioRequirement.Supported, requirement(integrated, canRecord))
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
            val platform =
                FakePlatform(callerAudio = ConversationDictationCallerAudioRequirement.Supported).apply {
                    sessionCallerAudioOwnedOverride = true
                }
            val f =
                fixture(
                    platform = platform,
                    targetValidationScope = this,
                    onBeforeRecognition = { events += "pause" },
                    onAfterAudioCapture = { events += "resume" },
                )
            val buffer = f.attachRealBuffer(ByteArray(8) { 1 }, finish = false, realSettlements = false)
            assertTrue(f.start())
            platform.listener.onReady()
            f.scheduler.advanceBy(18_000L)
            platform.listener.onEndOfSpeech()
            buffer.appendSpeech(ByteArray(8) { 2 })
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
            f.assertIdle("first phrase second phrase")
            assertEquals(listOf("pause", "resume"), events)
            assertFalse(buffer.hasPending)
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
