package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch
import org.junit.Assert.assertEquals
import org.junit.Test

/** A selection that is restored after its screen was recreated keeps what decides about each picture (#6279). */
class SavedRecipientPictureTest {
    /** Someone picked from the list, whose picture needs a reason to load, and someone found by a lookup. */
    @Test
    fun everyKindOfPersonComesBackAsSaved() {
        val people =
            listOf(
                person("aa"),
                person("bb").copy(isLookedUp = true),
                person("cc").copy(displayNameIsRealName = false),
                person("dd").copy(isLookedUp = true, displayNameIsRealName = false),
                person("ee").copy(hasNickname = true),
                person("ff").copy(hasNickname = true, isLookedUp = true),
            )
        assertEquals(people, restoredRecipients(people.flatMap(::savedRecipient)))
    }

    /** One person whose key repeats [byte]. */
    private fun person(byte: String) = RecipientSearch.Candidate(byte.repeat(32), "Hana $byte", "npub1$byte")
}
