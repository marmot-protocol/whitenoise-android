package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the direct-message block gate without changing membership precedence. */
class BlockedDmComposerGateTest {
    /** A confirmed block replaces the composer only for a resolved direct peer. */
    @Test
    fun blockedDirectPeerReplacesUsableComposer() {
        assertEquals(ComposerGate.BLOCKED, blockedDmComposerGate(ComposerGate.COMPOSER, "peer", true))
    }

    /** Missing mirror data and an explicit unblocked state keep the composer usable. */
    @Test
    fun unknownOrUnblockedPeerKeepsComposer() {
        assertEquals(ComposerGate.COMPOSER, blockedDmComposerGate(ComposerGate.COMPOSER, "peer", null))
        assertEquals(ComposerGate.COMPOSER, blockedDmComposerGate(ComposerGate.COMPOSER, "peer", false))
    }

    /** A group without a direct peer cannot inherit the blocked-DM gate. */
    @Test
    fun groupWithoutDirectPeerKeepsComposer() {
        assertEquals(ComposerGate.COMPOSER, blockedDmComposerGate(ComposerGate.COMPOSER, null, true))
    }

    /** Membership and invitation restrictions take precedence over a block notice. */
    @Test
    fun membershipAndInviteGatesOutrankBlockState() {
        listOf(ComposerGate.NOTICE, ComposerGate.INVITE, ComposerGate.FROZEN, ComposerGate.DISBANDED).forEach {
            assertEquals(it, blockedDmComposerGate(it, "peer", true))
        }
    }

    /** A composer counts as seen only once the member list is verified and a direct chat's block state is known. */
    @Test
    fun composerSettlesOnlyOnceMembershipAndBlockStateAreKnown() {
        assertTrue(composerSettled(ComposerGate.COMPOSER, membersVerified = true, directChat = false, blocked = null))
        assertTrue(composerSettled(ComposerGate.COMPOSER, membersVerified = true, directChat = true, blocked = false))
        assertFalse(
            "a composer shown before the member list is checked is only a placeholder",
            composerSettled(ComposerGate.COMPOSER, membersVerified = false, directChat = false, blocked = null),
        )
        assertFalse(
            "a direct chat's composer can still give way to the blocked notice",
            composerSettled(ComposerGate.COMPOSER, membersVerified = true, directChat = true, blocked = null),
        )
        assertFalse(composerSettled(ComposerGate.PENDING, membersVerified = true, directChat = false, blocked = null))
    }
}
