package dev.ipf.whitenoise.android.audio

/** Peak 0.0024 of full scale, the room noise measured on the test device. */
internal const val ROOM_AMPLITUDE = 80

/** Peak 0.09 of full scale, ordinary speech. */
internal const val SPEECH_AMPLITUDE = 3_000

private const val SAMPLES_PER_TENTH = CALLER_AUDIO_SAMPLE_RATE_HZ / 10

/** PCM whose tenths of a second have the peaks in [amplitudes]. */
internal fun dictationPcm(amplitudes: List<Int>): ByteArray {
    val samples = ShortArray(amplitudes.size * SAMPLES_PER_TENTH) { amplitudes[it / SAMPLES_PER_TENTH].toShort() }
    return ByteArray(samples.size * 2).also { conversationDictationEncodePcm16(samples, samples.size, it) }
}

/** Speech that pauses for the last 0.3 seconds of every second, so 70% of it is voice. */
internal fun dictationSpeech(
    seconds: Int,
    voice: Int = SPEECH_AMPLITUDE,
    room: Int = ROOM_AMPLITUDE,
): ByteArray = dictationPcm(List(seconds * 10) { if (it % 10 < 7) voice else room })

/** Distinct seven-letter words from [first] on, so no two parts of a transcript can be mistaken for each other. */
internal fun dictationWords(
    count: Int,
    first: Int = 0,
): String = (first until first + count).joinToString(" ") { "w${(100_000 + it)}" }
