package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where Stop sits relative to the voice launcher, and how wide the primary action row is. */
class ComposerSendSlotTest {
    @Test
    fun stopSitsBesideVoiceSharingSendsSpot() {
        assertTrue(composerStopBesideVoice(stopShown = true, voiceShown = true, voicePinnedToToolbar = false))
    }

    @Test
    fun stopAloneWhenVoiceIsPinnedOrAbsent() {
        assertFalse(composerStopBesideVoice(stopShown = true, voiceShown = true, voicePinnedToToolbar = true))
        assertFalse(composerStopBesideVoice(stopShown = true, voiceShown = false, voicePinnedToToolbar = false))
    }

    @Test
    fun noStopNoPairing() {
        assertFalse(composerStopBesideVoice(stopShown = false, voiceShown = true, voicePinnedToToolbar = false))
    }

    @Test
    fun rowWidthFollowsSlots() {
        assertEquals(0.dp, composerPrimaryActionWidth(48.dp, hidden = true, twoSlots = true))
        assertEquals(96.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = true))
        assertEquals(48.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = false))
    }
}
