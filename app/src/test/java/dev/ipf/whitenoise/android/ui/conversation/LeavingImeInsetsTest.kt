package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Test

class LeavingImeInsetsTest {
    /** Closing keeps the closed-keyboard layout; reaching zero settles; a new keyboard resumes normal insets. */
    @Test
    fun leavingImeSettlesOnlyWhenTheKeyboardClosesOrReopens() {
        listOf(
            Triple(Int.MAX_VALUE, 800, false),
            Triple(800, 400, false),
            Triple(400, 0, true),
            Triple(400, 450, true),
        ).forEach { (previous, bottom, settled) ->
            assertEquals("$previous -> $bottom", settled, imeLeavingSettled(previousBottom = previous, bottom = bottom))
        }
    }
}
