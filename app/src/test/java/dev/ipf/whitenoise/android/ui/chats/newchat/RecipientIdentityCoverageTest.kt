package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.repositorySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Recipient pickers must pass the same explicit identity through to the generic person row. */
class RecipientIdentityCoverageTest {
    /** A display key may still be empty while the profile cache warms. */
    @Test fun pickerProfileActionsUseTheAccountAwarePresenter() {
        for (picker in listOf("ContactPickerScreen", "NewChatFlow", "NewGroupRecipientPickerScreen")) {
            val source = mainSource("ui/chats/newchat/$picker.kt")
            assertTrue(picker, ".presentCandidateProfile(" in source)
            assertTrue(picker, ".ownsRecipientPicker(" in source)
            assertFalse(picker, "presentProfile(candidate.npub" in source)
            assertFalse(picker, "presentDiscoveredProfile(candidate.npub" in source)
        }
    }

    /** One non-recipient row per exemption. A second call in the same file needs its own review. */
    private val otherRows =
        mapOf(
            "ui/group/GroupRosterMutationUi.kt" to "Pending invite status has only an avatar seed.",
            "ui/settings/AgentDetailsScreen.kt" to "The row names a chat shared with the agent.",
            "ui/settings/BlockedUsersScreen.kt" to "This list unblocks an account.",
            "ui/share/ShareChatPickerAccountSheet.kt" to "The account switcher selects the sender.",
        )

    /** Discover direct calls across the app, including pickers outside the new-chat package. */
    @Test fun directPersonRowsDeclareTheirBadgeSourceOrHaveAReviewedException() {
        val call = Regex("""\bPersonRow\s*\(""")
        val missing = mutableListOf<String>()
        val root = mainSourceFile()
        for (file in appMainKotlinFiles()) {
            val source = file.readText()
            if ("PersonRow" !in source) continue
            val path = file.relativeTo(root).invariantSeparatorsPath
            for (match in call.findAll(source)) {
                if (source.take(match.range.first).trimEnd().endsWith("fun")) continue
                val args = source.kotlinBlockFrom(match.range.last, path, '(', ')')
                if (!Regex("""\bofficialAccount\s*=\s*(?!null\b)\w""").containsMatchIn(args)) missing += path
            }
        }
        assertEquals(otherRows.keys.sorted(), missing.sorted())
    }

    /** A generic item may represent a chat. Every person item must supply its account at construction. */
    @Test fun onlyReviewedChatPathsBuildGenericPickerItems() {
        val root = mainSourceFile()
        val call = Regex("""\bWhiteNoisePickerItem\s*\(""")
        val generic = mutableListOf<String>()
        for (file in appMainKotlinFiles()) {
            val source = file.readText()
            val path = file.relativeTo(root).invariantSeparatorsPath
            if ("WhiteNoisePickerItem" !in source || path == "ui/common/WhiteNoiseEntityPickerSheet.kt") continue
            for (match in call.findAll(source)) {
                val args = source.kotlinBlockFrom(match.range.last, path, '(', ')')
                assertFalse(path, "avatarSeed" in args || "avatarUrl" in args)
                generic += path
            }
        }
        assertEquals(
            listOf(
                "ui/chats/ChatPickerRow.kt",
                "ui/chats/GlobalSearchExecution.kt",
                "ui/chats/GlobalSearchFilterPicker.kt",
                "ui/settings/ChatFolderChatSelection.kt",
            ),
            generic.sorted(),
        )
    }

    /** Every surface that supplies or renders an official identity needs a release check for the badge. */
    @Test fun badgeSurfacesMapToManualBadgeChecks() {
        val root = mainSourceFile()
        val badge = Regex("""\b(OfficialVerifiedBadge\s*\(|officialAccount\s*=|WhiteNoisePickerItem\.person\s*\()""")
        val guide = "docs/manual-release-testing"
        val scenario = repositorySource("$guide/cases/PRO-014.md")
        assertTrue(scenario.contains("official badge", ignoreCase = true))
        for (file in appMainKotlinFiles()) {
            val source = file.readText()
            if ("@Composable" !in source || !badge.containsMatchIn(source)) continue
            val path = file.relativeTo(root).invariantSeparatorsPath
            val surface = repositorySource("$guide/surfaces/app/src/main/java/dev/ipf/whitenoise/android/$path.json")
            assertTrue("Map $path to the official badge check", "\"PRO-014\"" in surface)
        }
    }

    /** Exact matches, directory entries, selected contacts and the final review all show the recipient badge. */
    @Test fun addMembersAndShareUserUseTheRecipientRow() {
        val call = Regex("""\bRecipientPersonRow\s*\(""")
        assertEquals(3, call.findAll(mainSource("ui/chats/newchat/ContactPickerScreen.kt")).count())
        assertEquals(1, call.findAll(mainSource("ui/chats/newchat/SelectedMembersComponents.kt")).count())
    }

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
        assertTrue("Place the resolved key", recipient.contains("personKeyPlacement(title, person.subtitle, npub)"))
        assertTrue("Keep the resolved title on the shared row", recipient.contains("title = title,"))
        assertTrue("Keep the placed key on the shared row", recipient.contains("publicKey = key.publicKey,"))
        assertTrue("Respect the shared title placement rule", recipient.contains("publicKeyInTitle = key.inTitle,"))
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
