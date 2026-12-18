package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerSendClockCoverageTest {
    /** The previous bubble follows one interpolated position even while native padding is a frame behind. */
    @Test fun appliedPaddingCannotMakeThePreviousBubbleReverse() {
        for (startHeight in listOf(64f, 160f)) {
            val endHeight = 48f
            val insertedHeight = 34f
            val collapse = startHeight - endHeight
            val samples = listOf(1f, 0.9f, 0.6f, 0.25f, 0f, 0f)
            for ((before, now) in samples.zipWithNext()) {
                val consumed = endHeight + collapse * before
                val nativeOffset = collapse - insertedHeight - (consumed - endHeight)
                val shift = composerSendTranscriptShift(insertedHeight, startHeight, endHeight, consumed, now)
                assertEquals((collapse - insertedHeight) * (1f - now), nativeOffset + shift, 0.001f)
            }
        }
    }
}
