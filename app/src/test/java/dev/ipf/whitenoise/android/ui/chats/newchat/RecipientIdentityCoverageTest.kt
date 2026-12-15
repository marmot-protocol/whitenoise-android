package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The three recipient pickers must pass the same explicit identity through to the generic person row. */
class RecipientIdentityCoverageTest {
    /** Checks that each picker passes the recipient account ID to the shared row. */
    @Test fun allPickerRowsUseTheRecipientIdentity() {
        val pickers =
            mapOf(
                "NewMessagePresentation" to "NewMessagePersonRow",
                "FriendsOnMarmotSections" to "FriendsOnMarmotPersonRow",
                "GroupCreationPeople" to "GroupCreationPersonRow",
            )
        pickers.forEach { (file, row) ->
            val body = mainSource("ui/chats/newchat/$file.kt").functionBody(row)
            assertTrue(row, Regex("""\bRecipientPersonRow\(\s*person = person,""").containsMatchIn(body))
            assertFalse(row, Regex("""\bPersonRow\(""").containsMatchIn(body))
        }
        val recipient = mainSource("ui/chats/newchat/RecipientPersonRow.kt").functionBody("RecipientPersonRow")
        assertTrue(recipient.contains("officialAccount = candidate.accountIdHex,"))
        assertTrue(recipient.contains("personKeyPlacement(candidate.displayName, person.subtitle, candidate.npub)"))
    }

    /** Keeps member selection and group setup on the same row implementation. */
    @Test fun bothGroupStepsUseTheSameRow() {
        val selection = mainSource("ui/chats/newchat/NewGroupRecipientContent.kt").functionBody("newGroupPersonRows")
        val setup = mainSource("ui/chats/newchat/NewGroupSetupContent.kt").functionBody("NewGroupSetupContent")
        assertTrue(selection.contains("GroupCreationPersonRow("))
        assertTrue(setup.contains("GroupCreationPersonRow("))
    }

    /** Checks the sender and account picker use the same key placement rule. */
    @Test fun senderAndAccountSelectorShareTheKeyRule() {
        val header = mainSource("ui/share/ShareChatPickerChrome.kt").functionBody("ChatPickerSendingAccountRow")
        val sheet = mainSource("ui/share/ShareChatPickerAccountSheet.kt").functionBody("ShareChatPickerAccountItem")
        assertTrue(header.contains("personKeyPlacement("))
        assertTrue(sheet.contains("personKeyPlacement("))
    }
}
