package dev.ipf.whitenoise.android.media.sandbox

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pins the raw output kind numbers and the exact sets each parent/worker check accepts. */
class AvStreamOutputKindTest {
    private val acceptedKindsByTrack =
        mapOf(
            0 to setOf(0, 1, 2),
            1 to setOf(1, 3),
            2 to setOf(2, 4),
            3 to setOf(2, 4, 5),
        )

    @Test
    fun constantsEqualWireNumbers() {
        assertEquals(0, AvStreamProtocol.OUTPUT_END)
        assertEquals(1, AvStreamProtocol.OUTPUT_VIDEO)
        assertEquals(2, AvStreamProtocol.OUTPUT_AUDIO)
        assertEquals(3, AvStreamProtocol.OUTPUT_VIDEO_END)
        assertEquals(4, AvStreamProtocol.OUTPUT_AUDIO_END)
        assertEquals(5, AvStreamProtocol.OUTPUT_AUDIO_DEFERRED)
    }

    @Test
    fun readKindAcceptsExactlyTheTrackKinds() {
        for (track in -1..4) {
            for (kind in -1..6) {
                val expected = kind in acceptedKindsByTrack[track].orEmpty()
                val accepted = runCatching { AvStreamProtocol.requireReadKind(track, kind) }.isSuccess
                assertEquals("track=$track kind=$kind", expected, accepted)
            }
        }
    }

    @Test
    fun outputAcceptsExactlyTheKindsAllowedByRequestedTracks() {
        for (kind in -1..6) {
            for (video in listOf(false, true)) {
                for (audio in listOf(false, true)) {
                    val expected =
                        when (kind) {
                            0 -> true
                            1, 3 -> video
                            2, 4 -> audio
                            5 -> video && audio
                            else -> false
                        }
                    val accepted = runCatching { AvStreamOutput.from(valuesFor(kind), 1, video, audio) }
                    assertEquals("kind=$kind video=$video audio=$audio", expected, accepted.isSuccess)
                    accepted.getOrNull()?.let { assertEquals(kind, it.kind) }
                }
            }
        }
    }

    /** Otherwise-valid scalars for the kind, with a one-pixel edge budget. */
    private fun valuesFor(kind: Int): LongArray =
        when (kind) {
            1 -> longArrayOf(1, 1, 1, 0, 0, 0, 4)
            2 -> longArrayOf(2, 0, 0, 8000, 1, 0, 2)
            else -> longArrayOf(kind.toLong(), 0, 0, 0, 0, 0, 0)
        }
}
