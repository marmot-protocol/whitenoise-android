package dev.ipf.whitenoise.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnboardingEntryTest {
    @Test
    fun `personal invite keeps existing setup until first-run setup has started`() {
        val nickname = "Sunny Otter"
        assertEquals(nickname, firstRunNicknameForEntry(nickname, false, openedFromPersonalInvite = false))
        assertNull(firstRunNicknameForEntry(nickname, false, openedFromPersonalInvite = true))
        assertEquals(nickname, firstRunNicknameForEntry(nickname, true, openedFromPersonalInvite = true))
        assertNull(firstRunNicknameForEntry(null, true, openedFromPersonalInvite = false))
    }
}
