package dev.ipf.whitenoise.android.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProfileSheetContactEditorCoverageTest {
    /** The Contact settings private-details row adapts its title and value to saved nickname and notes (#5352). */
    @Test fun privateDetailsRowLabelsAdaptToNicknameAndNotes() {
        val title = "Nickname & notes"
        val addTitle = "Add nickname & notes"
        val notesSaved = "Notes saved"
        listOf(
            Triple("nickname only", "Alice" to false, ContactPrivateDetailsRowLabels(title, "Alice")),
            Triple("nickname with notes", "Alice" to true, ContactPrivateDetailsRowLabels(title, "Alice")),
            Triple("trimmed nickname", "  Alice  " to false, ContactPrivateDetailsRowLabels(title, "Alice")),
            Triple("blank nickname with notes", "   " to true, ContactPrivateDetailsRowLabels(title, notesSaved)),
            Triple("notes only", null to true, ContactPrivateDetailsRowLabels(title, notesSaved)),
            Triple("neither", null to false, ContactPrivateDetailsRowLabels(addTitle, null)),
        ).forEach { (case, details, expected) ->
            assertEquals(
                case,
                expected,
                personProfilePrivateDetailsRowLabels(
                    contactNickname = details.first,
                    hasPrivateNotes = details.second,
                    nicknameAndNotesLabel = title,
                    addNicknameAndNotesLabel = addTitle,
                    notesSavedLabel = notesSaved,
                ),
            )
        }
    }

    /** Profile root and Contact settings keep the nickname cue and rendered row-label helper wired (#5352). */
    @Test fun profileContactSettingsAndEditorKeepNicknameDiscoveryWired() {
        val profileDir = sourceFile("app/src/main/java/dev/ipf/whitenoise/android/ui/profile")
        val sections = File(profileDir, "PersonProfileSections.kt").readText()
        val sheet = File(profileDir, "ProfileSheet.kt").readText()
        assertTrue(
            "PersonProfilePrimaryGroup must show the Contact settings nickname cue subtitle",
            sections.contains("subtitle = stringResource(R.string.profile_contact_settings_subtitle)"),
        )
        assertTrue(
            "PersonProfileContactSettingsScreen must derive its row via personProfilePrivateDetailsRowLabels",
            sections.contains("personProfilePrivateDetailsRowLabels("),
        )
        assertTrue(
            "ProfileSheet must forward contactNickname into PersonProfileContactSettingsScreen",
            sheet.contains("contactNickname = contactNickname,"),
        )
        assertTrue(
            "ProfileSheet private editor must label its nickname input with profile_contact_name_hint",
            sheet.contains("label = { Text(stringResource(R.string.profile_contact_name_hint)) }"),
        )
    }

    private fun sourceFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("..", relativePath))
        return checkNotNull(candidates.firstOrNull { it.exists() }) {
            "Could not locate $relativePath from ${File(".").absolutePath}"
        }
    }
}
