package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticInviteAcceptanceTest {
    @Test
    fun pendingInviteBecomesUsableImmediately() {
        val pending = group(pendingConfirmation = true, archived = true)
        val optimistic = optimisticAcceptedInvite(pending)
        assertFalse(optimistic.pendingConfirmation)
        assertFalse(optimistic.archived)
    }

    @Test
    fun failureRollsBackOnlyTheUnreconciledOptimisticProjection() {
        val pending = group(pendingConfirmation = true)
        val optimistic = optimisticAcceptedInvite(pending)
        assertEquals(pending, rollbackOptimisticAcceptedInvite(optimistic, optimistic, pending))
        val authoritative = optimistic.copy(name = "Updated while accepting")
        assertSame(authoritative, rollbackOptimisticAcceptedInvite(authoritative, optimistic, pending))
        assertTrue(authoritative.name.startsWith("Updated"))
    }

    private fun group(
        pendingConfirmation: Boolean,
        archived: Boolean = false,
    ) = stateBGroupRecord().copy(
        groupIdHex = "group",
        profilePresent = true,
        name = "Invite",
        relays = emptyList(),
        nostrGroupIdHex = "nostr-group",
        archived = archived,
        pendingConfirmation = pendingConfirmation,
        welcomerAccountIdHex = "welcomer",
        viaWelcomeMessageIdHex = "welcome",
    )
}
