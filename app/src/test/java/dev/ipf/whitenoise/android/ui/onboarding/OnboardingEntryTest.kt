package dev.ipf.whitenoise.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnboardingEntryTest {
    private val nickname = "Sunny Otter"

    private fun entry(
        setupStarted: Boolean = false,
        canAutoStart: Boolean = true,
        invite: Boolean = false,
        name: String? = nickname,
    ) = firstRunNicknameForEntry(name, setupStarted, canAutoStart, openedFromPersonalInvite = invite)

    @Test
    fun `personal invite keeps existing setup until first-run setup has started`() {
        assertEquals(nickname, entry())
        assertNull(entry(invite = true))
        assertEquals(nickname, entry(setupStarted = true, invite = true))
        assertNull(entry(setupStarted = true, name = null))
    }

    /** Back from an invite or from account setup must not reopen first-run Chats once its automatic start is spent. */
    @Test
    fun `a spent automatic start opens Welcome unless setup is under way`() {
        assertNull(entry(canAutoStart = false))
        assertEquals(nickname, entry(setupStarted = true, canAutoStart = false))
    }
}
