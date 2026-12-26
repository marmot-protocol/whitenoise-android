package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch
import org.junit.Assert.assertEquals
import org.junit.Test

/** A selection that is restored after its screen was recreated keeps what decides about each picture (#6279). */
class SavedRecipientPictureTest {
    /** Known from a chat that withholds pictures, from a joined one, from no chat, and found by a lookup. */
    @Test
    fun everyKindOfPersonComesBackAsSaved() {
        val people =
            listOf(
                person("aa").copy(knownFromChats = RecipientSearch.KnownFromChats("44".repeat(32))),
                person("bb").copy(knownFromChats = RecipientSearch.KnownFromChats(null)),
                person("cc"),
                person("dd").copy(isLookedUp = true),
            )
        assertEquals(people, restoredRecipients(people.flatMap(::savedRecipient)))
    }

    /** One person whose key repeats [byte]. */
    private fun person(byte: String) = RecipientSearch.Candidate(byte.repeat(32), "Hana $byte", "npub1$byte")
}
