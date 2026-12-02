package dev.ipf.whitenoise.android.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnboardingEntryTest {
    private val nickname = "Sunny Otter"

    private fun entry(
        setupStarted: Boolean = false,
        invite: Boolean = false,
        name: String? = nickname,
    ) = firstRunNicknameForEntry(name, setupStarted, openedFromPersonalInvite = invite)

    @Test
    fun `personal invite keeps existing setup until first-run setup has started`() {
        assertEquals(nickname, entry())
        assertNull(entry(invite = true))
        assertEquals(nickname, entry(setupStarted = true, invite = true))
        assertNull(entry(setupStarted = true, name = null))
    }

    /** Showing first-run Chats creates nothing, so a prepared name always opens it outside a personal invite. */
    @Test
    fun `a prepared name opens first-run Chats without an invite`() {
        assertEquals(nickname, entry())
        assertNull(entry(name = null))
    }
}
