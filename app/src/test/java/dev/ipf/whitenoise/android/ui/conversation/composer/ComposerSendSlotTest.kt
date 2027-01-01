package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** How wide the primary action row is. */
class ComposerSendSlotTest {
    @Test
    fun rowWidthFollowsSlots() {
        assertEquals(0.dp, composerPrimaryActionWidth(48.dp, hidden = true, twoSlots = true))
        assertEquals(96.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = true))
        assertEquals(48.dp, composerPrimaryActionWidth(48.dp, hidden = false, twoSlots = false))
    }
}
