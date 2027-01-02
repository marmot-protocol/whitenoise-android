package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.ManualDeviceFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Opt-in benchmark of minutes-long dictation through the installed speech app.
 *
 * Only the recorder is replaced: it supplies public speech at the speed of a microphone, so capture,
 * buffering, recognition requests, retries and the draft write are the production ones.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class LongDictationPairedDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()

    /** Runs only in an isolated test build that asks for it, and never in the ordinary connected suite. */
    @Before
    fun requireIsolatedFixture() {
        assumeTrue(args.getString("longDictationFixture") == "true")
        val app = instrumentation.targetContext
        assertTrue(
            "The dictation fixture requires an isolated preview package",
            app.packageName.matches(Regex("""dev\.ipf\.whitenoise\.android\.preview\.pr[0-9]+""")),
        )
        assertEquals(args.getString("expectedFixtureUser")?.toInt(), Process.myUid() / UIDS_PER_USER)
        val service = Settings.Secure.getString(app.contentResolver, "voice_recognition_service").orEmpty()
        assertEquals(
            OFFLINE_SPEECH_TO_TEXT_PACKAGE,
            ComponentName.unflattenFromString(service)?.packageName,
        )
        val provider = app.packageManager.getPackageInfo(OFFLINE_SPEECH_TO_TEXT_PACKAGE, 0)
        assertEquals(
            args.getString("expectedProviderVersion")?.toLong(),
            PackageInfoCompat.getLongVersionCode(provider),
        )
    }

    /** Plays each clip at speaking speed into the installed speech app and scores the text that reaches the draft. */
    @Test
    fun longSpeechReachesTheDraftWithoutAGap() {
        val clips = args.getString("dictationClips")?.split(',') ?: DEFAULT_CLIPS
        val failures = clips.mapNotNull { clip -> measure(clip) }
        assertTrue(failures.joinToString(), failures.isEmpty())
    }

    /** Reports one recording and returns why it failed, so every recording is measured. */
    private fun measure(clip: String): String? {
        val result = dictate(pcm(clip))
        val score = DictationWordScore.of(asset("$clip.txt").decodeToString(), result.text)
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString("dictationClip", clip)
                putString("dictationOutcome", result.outcome)
                putInt("dictationSpokenWords", score.spoken)
                putInt("dictationKeptPercent", score.keptPercent)
                putInt("dictationAddedPercent", score.addedPercent)
                putInt("dictationLongestAddedRun", score.longestAddedRun)
                putInt("dictationLongestRepeat", score.longestRepeat)
                putInt("dictationLongestLostRun", score.longestLostRun)
                putLong("dictationStopToTextMillis", result.stopToTextMillis)
                putBoolean("dictationHeardWholeRecording", result.heardEverything)
                putString("dictationText", result.text)
            },
        )
        val complete =
            result.outcome == "written" &&
                result.heardEverything &&
                score.keptPercent >= MIN_KEPT_PERCENT &&
                score.longestLostRun <= MAX_LOST_RUN &&
                score.addedPercent <= MAX_ADDED_PERCENT &&
                score.longestAddedRun <= MAX_ADDED_RUN &&
                score.longestRepeat == 0
        return if (complete) null else "$clip: ${result.outcome}, $score, whole=${result.heardEverything}"
    }

    /** One dictation of [audio] from the first sample to Paste and the settled draft. */
    @Suppress("LongMethod")
    private fun dictate(audio: ByteArray): Result {
        val device = MicrophonePacedRecorder(audio)
        val platform = platformRecording(device)
        var draft = TextFieldValue()
        var revision = 0L
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, revision) },
                writeDraft = { _, _, _, newDraft ->
                    draft = newDraft
                    ++revision
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                offlineDisclosureAccepted = { true },
                sendTranscriptIfOriginUnchanged = { error("The benchmark must never send a message") },
            )
        try {
            var started = false
            instrumentation.runOnMainSync {
                started = controller.requestStart("device-fixture", "00".repeat(32), draft)
            }
            assertTrue(started)
            val spokenMillis = audio.size / BYTES_PER_MILLI
            val speechDeadline = SystemClock.elapsedRealtime() + spokenMillis + START_MARGIN_MILLIS
            var state = stateOf(controller)
            while (!device.consumed.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                state = stateOf(controller)
                val ended = state is ConversationDictationState.Failed || state == ConversationDictationState.Idle
                if (ended || SystemClock.elapsedRealtime() > speechDeadline) break
            }
            val heardEverything = device.consumed.count == 0L
            val stoppedAt = SystemClock.elapsedRealtime()
            instrumentation.runOnMainSync { controller.paste() }
            val deadline = stoppedAt + RESULT_MARGIN_MILLIS
            do {
                state = stateOf(controller)
                if (state is ConversationDictationState.Failed || state == ConversationDictationState.Idle) break
                Thread.sleep(POLL_MILLIS)
            } while (SystemClock.elapsedRealtime() < deadline)
            val outcome =
                when {
                    state is ConversationDictationState.Failed -> "failed:${state.reason}"
                    state != ConversationDictationState.Idle -> "timeout"
                    draft.text.isEmpty() -> "empty"
                    else -> "written"
                }
            return Result(outcome, draft.text, SystemClock.elapsedRealtime() - stoppedAt, heardEverything)
        } finally {
            instrumentation.runOnMainSync { controller.cancel() }
        }
    }

    /** The controller belongs to the main thread, so its state is read there. */
    private fun stateOf(controller: ConversationDictationController): ConversationDictationState {
        lateinit var state: ConversationDictationState
        instrumentation.runOnMainSync { state = controller.state }
        return state
    }

    /** Uses the capture mode the installed speech app declares, exactly as the composer does. */
    private fun platformRecording(device: ConversationDictationAudioCaptureDevice): ConversationDictationPlatform {
        val app = instrumentation.targetContext
        val platform = AndroidConversationDictationPlatform(app)
        val service =
            checkNotNull(
                ComponentName.unflattenFromString(
                    Settings.Secure.getString(app.contentResolver, "voice_recognition_service").orEmpty(),
                ),
            )
        val continuous = app.packageManager.supportsContinuousCallerAudio(service)
        val field = AndroidConversationDictationPlatform::class.java.getDeclaredField("callerAudio")
        field.isAccessible = true
        field.set(
            platform,
            ConversationDictationCaptureOwner {
                ConversationDictationCallerAudio.forDevice(device, sessionId = 1L, continuousStreaming = continuous)
            },
        )
        return platform
    }

    /** A file from the test package. */
    private fun asset(name: String): ByteArray =
        instrumentation.context.assets
            .open("dictation-long/$name")
            .use { it.readBytes() }

    /** The decoded 16 kHz samples of [clip]. */
    private fun pcm(clip: String): ByteArray {
        val file = File.createTempFile("dictation", ".ogg", instrumentation.targetContext.cacheDir)
        try {
            file.writeBytes(asset("$clip.ogg"))
            val pcm = ByteArrayOutputStream()
            runBlocking { decodeAttachmentPcm(file) { pcm.write(it.bytes) } }
            return pcm.toByteArray()
        } finally {
            file.delete()
        }
    }

    private data class Result(
        val outcome: String,
        val text: String,
        val stopToTextMillis: Long,
        val heardEverything: Boolean,
    )

    /** Hands out samples no faster than a microphone records them, then room silence. */
    private class MicrophonePacedRecorder(
        raw: ByteArray,
    ) : ConversationDictationAudioCaptureDevice {
        private val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        private var startedAt = 0L
        private var delivered = 0L
        val consumed = CountDownLatch(1)
        override val initialized = true

        @Volatile
        override var recording = false
            private set

        /** Starts the clock that paces the samples. */
        override fun start() {
            startedAt = SystemClock.elapsedRealtime()
            recording = true
        }

        /** Waits until a microphone would have recorded the requested samples. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            val dueAt = startedAt + (delivered + target.size) / SAMPLES_PER_MILLI
            val early = dueAt - SystemClock.elapsedRealtime()
            if (early > 0) {
                if (!waitForSamples) return 0
                Thread.sleep(early)
            }
            delivered += target.size
            val samples = minOf(pcm.remaining(), target.size)
            pcm.get(target, 0, samples)
            target.fill(0, samples, target.size)
            if (!pcm.hasRemaining()) consumed.countDown()
            return target.size
        }

        override fun stop() {
            recording = false
        }

        override fun release() = Unit
    }

    private companion object {
        val DEFAULT_CLIPS = listOf("en2-a", "de2-a", "en5-a")
        const val UIDS_PER_USER = 100_000
        const val SAMPLES_PER_MILLI = 16L
        const val BYTES_PER_MILLI = 32L
        const val POLL_MILLIS = 100L
        const val START_MARGIN_MILLIS = 60_000L
        const val RESULT_MARGIN_MILLIS = 300_000L
        const val MIN_KEPT_PERCENT = 85
        const val MAX_LOST_RUN = 10

        /**
         * Reference texts differ from the speech in some words.
         * A short sentence written twice stays below this limit.
         */
        const val MAX_ADDED_PERCENT = 15

        /** A few misheard words in a row are allowed. This limit does not detect a shorter repeated sentence. */
        const val MAX_ADDED_RUN = 8
    }
}
