package dev.ipf.whitenoise.android.ui.onboarding

import dev.ipf.whitenoise.android.state.FirstRunAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnboardingEntryTest {
    @Test
    fun `personal invite keeps existing setup until a first-run action was confirmed`() {
        val nickname = "Sunny Otter"
        assertEquals(nickname, firstRunNicknameForEntry(nickname, null, openedFromPersonalInvite = false))
        assertNull(firstRunNicknameForEntry(nickname, null, openedFromPersonalInvite = true))
        FirstRunAction.entries.forEach { action ->
            assertEquals(nickname, firstRunNicknameForEntry(nickname, action, openedFromPersonalInvite = true))
        }
    }
}
