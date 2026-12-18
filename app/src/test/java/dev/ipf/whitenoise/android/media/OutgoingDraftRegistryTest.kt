package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app-wide draft registry (#3373): every lookup for one account and conversation shares its drafts, so a
 * replaced controller or screen keeps every pick's draft, and an ended send retires into its draft's own domain.
 */
class OutgoingDraftRegistryTest {
    private val retired = mutableListOf<MediaTrustDomain>()
    private val registry = OutgoingDraftRegistry { retired += it }

    /** Lookups for one conversation share its drafts, while another conversation or account never does. */
    @Test
    fun lookupsForOneConversationShareItsDrafts() {
        val first = registry.domain(ACCOUNT, GROUP, "slot-a")
        assertTrue(first is MediaTrustDomain.Outgoing)
        assertEquals(first, registry.domain(ACCOUNT, GROUP, "slot-b"))
        assertNotEquals(first, registry.domain(ACCOUNT, "other-group", "slot-a"))
        assertNotEquals(first, registry.domain("other-account", GROUP, "slot-a"))
        assertEquals(MediaTrustDomain.Unique, registry.domain(null, GROUP, "slot-a"))
        assertEquals(MediaTrustDomain.Unique, registry.domain(ACCOUNT, GROUP, null))
    }

    /** A sent pick keeps its domain after the composer moves on, and its draft retires into that domain. */
    @Test
    fun anEndedSendRetiresItsDraftsDomain() {
        val sent = registry.domain(ACCOUNT, GROUP, "slot-a")
        registry.retain(ACCOUNT, GROUP, setOf("slot-a"))
        val send = registry.beginSend(ACCOUNT, GROUP, listOf("slot-a"))
        registry.retain(ACCOUNT, GROUP, emptySet())
        assertNotEquals(sent, registry.domain(ACCOUNT, GROUP, "slot-b"))
        assertEquals(sent, registry.domain(ACCOUNT, GROUP, "slot-a"))
        registry.endSend(send)
        assertEquals(listOf(sent), retired)
    }

    /** Signing an account out drops only its conversations, and the ones that remain keep their drafts. */
    @Test
    fun forgettingAnAccountDropsOnlyItsConversations() {
        val kept = registry.domain("other-account", GROUP, "slot-a")
        registry.domain(ACCOUNT, GROUP, "slot-a")
        registry.domain(ACCOUNT, "other-group", "slot-a")
        assertEquals(3, registry.conversationCount)

        registry.forgetAccount(ACCOUNT)

        assertEquals(1, registry.conversationCount)
        assertEquals(kept, registry.domain("other-account", GROUP, "slot-b"))
        assertEquals(1, registry.conversationCount)
    }

    /** Leaving a chat drops its drafts, unless one of its sends still runs; other chats keep theirs. */
    @Test
    fun forgettingAConversationWaitsForItsRunningSends() {
        val kept = registry.domain(ACCOUNT, "other-group", "slot-a")
        val sent = registry.domain(ACCOUNT, GROUP, "slot-a")
        val send = registry.beginSend(ACCOUNT, GROUP, listOf("slot-a"))

        registry.forgetConversation(ACCOUNT, GROUP)
        assertEquals(2, registry.conversationCount)
        assertEquals(sent, registry.domain(ACCOUNT, GROUP, "slot-a"))

        registry.endSend(send)
        registry.forgetConversation(ACCOUNT, GROUP)
        assertEquals(1, registry.conversationCount)
        assertEquals(kept, registry.domain(ACCOUNT, "other-group", "slot-a"))
        registry.forgetConversation(ACCOUNT, "never-picked")
        assertEquals(1, registry.conversationCount)
    }

    /** A forgotten conversation retires its composer's draft, and its emptied composer does not bring it back. */
    @Test
    fun aForgottenConversationRetiresItsDraftsAndStaysGone() {
        val staged = registry.domain(ACCOUNT, GROUP, "slot-a")
        registry.retain(ACCOUNT, GROUP, setOf("slot-a"))

        registry.forgetConversation(ACCOUNT, GROUP)
        assertEquals(listOf(staged), retired)
        registry.retain(ACCOUNT, GROUP, emptySet())
        assertEquals(0, registry.conversationCount)
        assertNotEquals(staged, registry.domain(ACCOUNT, GROUP, "slot-a"))
    }

    private companion object {
        const val ACCOUNT = "account"
        const val GROUP = "group"
    }
}
