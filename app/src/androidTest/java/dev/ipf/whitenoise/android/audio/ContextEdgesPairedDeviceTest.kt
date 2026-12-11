package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opt-in test of the real Android recognition service with synthetic PCM and an isolated app. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ContextEdgesPairedDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun requireIsolatedFixture() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("dictationContextFixture") == "true")
        val app = instrumentation.targetContext
        assertTrue(
            "The dictation fixture requires an isolated preview package",
            app.packageName.matches(Regex("""dev\.ipf\.whitenoise\.android\.preview\.pr[0-9]+""")),
        )
        // Android assigns each user a disjoint range of 100,000 UIDs.
        assertEquals(args.getString("expectedFixtureUser")?.toInt(), Process.myUid() / 100_000)
        val expectedService =
            ComponentName(
                OFFLINE_SPEECH_TO_TEXT_PACKAGE,
                "dev.notune.transcribe.VoiceRecognitionService",
            )
        assertEquals(
            expectedService,
            ComponentName.unflattenFromString(
                Settings.Secure.getString(app.contentResolver, "voice_recognition_service").orEmpty(),
            ),
        )
        assertTrue(app.packageManager.callerAudioContextEdges(expectedService) != null)
        val provider = app.packageManager.getPackageInfo(OFFLINE_SPEECH_TO_TEXT_PACKAGE, 0)
        assertEquals(
            args.getString("expectedProviderVersion")?.toLong(),
            PackageInfoCompat.getLongVersionCode(provider),
        )
    }

    @Test
    fun productionComposerPastesOneContinuousSentence() {
        val continuation = dictate("live-mid-0")
        assertEquals(
            SHARED_PREFIX +
                "At the end of the meeting, we decided to take the final checklist to the front desk before lunch.",
            continuation,
        )
    }

    @Test
    fun productionComposerPreservesAGenuineSentenceBreak() {
        val sentenceBreak = dictate("live-true-500")
        assertEquals(
            SHARED_PREFIX +
                "At the end of the meeting, we left the checklist by the front desk. " +
                "Everyone went back to work before lunch.",
            sentenceBreak,
        )
    }

    private fun dictate(fixture: String): String {
        val audio =
            instrumentation.context.assets
                .open("context/$fixture.pcm")
                .use { it.readBytes() }
        val device = FixtureRecorder(audio)
        val platform = fixturePlatform(device)
        var draft = TextFieldValue()
        var revision = 0L
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, revision) },
                writeDraft = { _, _, expected, newDraft ->
                    assertEquals(revision, expected)
                    draft = newDraft
                    ++revision
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                offlineDisclosureAccepted = { true },
                sendTranscriptIfOriginUnchanged = { error("Fixture must never send a message") },
            )
        var text = ""
        val deadline = SystemClock.elapsedRealtime() + 90_000
        try {
            var started = false
            var selectedProvider: String? = null
            assertTrue(platform.hasRecordAudioPermission())
            instrumentation.runOnMainSync {
                started = controller.requestStart("device-fixture", "00".repeat(32), draft)
                selectedProvider = platform.speechProviderPackage()
            }
            assertTrue(started)
            assertEquals(OFFLINE_SPEECH_TO_TEXT_PACKAGE, selectedProvider)
            assertTrue("White Noise did not read the fixture", device.consumed.await(25, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { controller.paste() }
            while (text.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
                var failed = false
                instrumentation.runOnMainSync {
                    val state = controller.state
                    failed = state is ConversationDictationState.Failed
                    if (state == ConversationDictationState.Idle) text = draft.text
                }
                assertFalse("Dictation failed", failed)
                if (text.isEmpty()) Thread.sleep(100)
            }
            assertFalse("No transcript pasted before deadline", text.isEmpty())
            return text
        } finally {
            instrumentation.runOnMainSync { controller.cancel() }
        }
    }

    private fun fixturePlatform(device: FixtureRecorder): AndroidConversationDictationPlatform {
        val app = instrumentation.targetContext
        val platform = AndroidConversationDictationPlatform(app)
        val captureOwner =
            ConversationDictationCaptureOwner {
                ConversationDictationCallerAudio(
                    device,
                    ConversationDictationAudioChunkBuffer(
                        sessionId = 1,
                        minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                    ),
                )
            }
        // Replace only the recorder factory. Provider selection, chunking, real pipe,
        // Android SpeechRecognizer, recognition generations and draft writes are production code.
        val field = AndroidConversationDictationPlatform::class.java.getDeclaredField("callerAudio")
        field.isAccessible = true
        field.set(platform, captureOwner)
        return platform
    }

    private class FixtureRecorder(
        raw: ByteArray,
    ) : ConversationDictationAudioCaptureDevice {
        private val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val consumed = CountDownLatch(1)
        override val initialized = true

        @Volatile
        override var recording = false
            private set

        override fun start() {
            recording = true
        }

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (waitForSamples) Thread.sleep(20)
            if (!pcm.hasRemaining()) {
                // The caller has appended the last real samples. A running
                // microphone supplies silence until the composer starts draining.
                consumed.countDown()
                return if (waitForSamples) {
                    target.fill(0)
                    target.size
                } else {
                    0
                }
            }
            val samples = minOf(pcm.remaining(), target.size)
            pcm.get(target, 0, samples)
            return samples
        }

        override fun stop() {
            recording = false
        }

        override fun release() = Unit
    }

    private companion object {
        const val SHARED_PREFIX =
            "We spent the morning checking the labels on the boxes and " +
                "writing down the names of everyone who has a key. " +
                "Each team sent one person to help with the count. "
    }
}
