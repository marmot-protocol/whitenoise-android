package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import java.util.Random as GaussianRandom

private const val FAN_LEVEL = 1_500

/** A cut near quiet audio keeps brief peaks and repeated words until the transcript can account for them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationReplayBoundaryTest : ConversationDictationRecordedAudioHarness() {
    /** A peak that is too brief to raise the average above the fan still preserves the piece for another try. */
    @Test
    fun aBriefPeakAboveTheFanGetsAnotherAttempt() {
        assertBriefPeakGetsAnotherAttempt(dictationPcm(List(440) { FAN_LEVEL }))
    }

    /** A 1 ms burst also retains the piece when the fan has ordinary peaks of its own. */
    @Test
    fun aBriefPeakAboveVaryingFanNoiseGetsAnotherAttempt() {
        assertBriefPeakGetsAnotherAttempt(varyingFanPcm())
    }

    private fun assertBriefPeakGetsAnotherAttempt(fan: ByteArray) {
        val peak = dictationPcm(listOf(FAN_LEVEL * 2))
        val frame = DICTATION_LEVEL_FRAME_BYTES
        peak.copyInto(fan, 200 * frame, endIndex = frame / 100)
        val f = recording(dictationSpeech(16, voice = 6_000, room = FAN_LEVEL) + fan)
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(20))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val chunkId = checkNotNull(f.platform.session.callerAudioRequest()).chunk.chunkId
        val asked = f.platform.sessions.size

        answerPieces(f, null)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(asked + 1, f.platform.sessions.size)
        assertEquals(chunkId, checkNotNull(f.platform.session.callerAudioRequest()).chunk.chunkId)
    }

    /** Ordinary instantaneous peaks in a steady fan still let a blank piece settle. */
    @Test
    fun steadyFanNoiseWithVaryingSamplesLetsPasteAndSendFinish() {
        assertPasteAndSendFinishWithNoise(varyingFanPcm())
    }

    /** Filtered noise can have larger outliers over a full piece than in a typical short frame. */
    @Test
    fun steadyLowPassNoiseLetsPasteAndSendFinish() {
        val random = GaussianRandom(6_618)
        var level = 0.0
        val samples =
            ShortArray(44 * CALLER_AUDIO_SAMPLE_RATE_HZ) {
                level = 0.68 * level + 650 * random.nextGaussian()
                (level / 12).toInt().toShort()
            }
        val noise = ByteArray(samples.size * 2)
        conversationDictationEncodePcm16(samples, samples.size, noise)
        assertPasteAndSendFinishWithNoise(noise)
    }

    /** These fixtures model steady noise below the ended-recording room-noise limit. */
    private fun assertPasteAndSendFinishWithNoise(fan: ByteArray) {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(16, voice = 6_000, room = FAN_LEVEL) + fan)
            finish(f, mode)

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, dictationWords(20), null, null)

            assertDelivered(f, dictationWords(20), mode)
        }
    }

    /** A 100 Hz tone and broadband noise give a stationary signal whose peaks exceed its average level. */
    private fun varyingFanPcm(): ByteArray {
        val random = Random(6_614)
        val period = CALLER_AUDIO_SAMPLE_RATE_HZ / 100
        val tone = IntArray(period) { (700 * sin(2 * PI * it / period)).toInt() }
        val samples =
            ShortArray(44 * CALLER_AUDIO_SAMPLE_RATE_HZ) {
                ((tone[it % period] + random.nextInt(-800, 801)) / 8).toShort()
            }
        return ByteArray(samples.size * 2).also { conversationDictationEncodePcm16(samples, samples.size, it) }
    }

    /** A blank opening piece must keep its place when a later sentence shares little or no text. */
    @Test
    fun aBlankOpeningPieceKeepsTheSentencesInOrderForPasteAndSend() {
        val opening = "Take the red one."
        val laterSentences = listOf("Call me on Friday.", "The call is on Friday.")
        for (mode in ConversationDictationDeliveryMode.entries) {
            for (later in laterSentences) {
                val f = recording(dictationPcm(speechWithSofterBoundary(1_000)))
                finish(f, mode)
                f.platform.listener.onResult(opening)
                answerPieces(f, null, null, null, later)
                assertDelivered(f, "$opening $later", mode)
            }
        }
    }

    /** A single shared word next to a gap could have been spoken once on each side. */
    @Test
    fun aRepeatedWordAtANearbyCutSurvivesFillingTheGap() {
        val f = recording(dictationPcm(speechWithSofterBoundary(1_000)))
        f.controller.paste()
        f.platform.listener.onResult("Cancel the event on Friday.")

        answerPieces(f, null, null, null, "Friday or Saturday could work.")

        assertDelivered(f, "Cancel the event on Friday. Friday or Saturday could work.")
    }
}

internal fun speechWithSofterBoundary(amplitude: Int): List<Int> =
    List(400) {
        when {
            it < 90 -> ROOM_AMPLITUDE
            it in 190..209 -> amplitude
            else -> SPEECH_AMPLITUDE
        }
    }
