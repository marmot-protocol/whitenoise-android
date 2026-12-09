package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where Stop sits relative to the voice launcher, and how wide the primary action row is. */
class ComposerSendSlotTest {
    /** Stop pairs with voice only when both show and voice is not pinned to the toolbar. */
    @Test
    fun stopSitsBesideVoiceOnlyWhenBothShowAndVoiceIsUnpinned() {
        listOf(
            listOf(true, true, false) to true,
            listOf(true, true, true) to false,
            listOf(true, false, false) to false,
            listOf(false, true, false) to false,
        ).forEach { (flags, beside) ->
            assertEquals(
                "stop, voice, pinned = $flags",
                beside,
                composerStopBesideVoice(stopShown = flags[0], voiceShown = flags[1], voicePinnedToToolbar = flags[2]),
            )
        }
    }

    @Test
    fun rowWidthFollowsSlots() {
        assertEquals(0.dp, composerPrimaryActionWidth(48.dp, hidden = true, twoSlots = true))
        assertEquals(96.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = true))
        assertEquals(48.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = false))
    }
}
