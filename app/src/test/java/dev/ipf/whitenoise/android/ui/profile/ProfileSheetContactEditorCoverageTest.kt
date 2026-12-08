package dev.ipf.whitenoise.android.ui.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileSheetContactEditorCoverageTest {
    /** The contact row shows the nickname, else a notes label, else the add prompt. */
    @Test fun rowValuePrefersNicknameThenNotesLabelThenTheAddPrompt() {
        val addLabel = "Add nickname & notes"
        val notesLabel = "Notes"
        listOf(
            Triple("nickname only", "Alice" to null, "Alice"),
            Triple("nickname with notes", "Alice" to "private note", "Alice"),
            Triple("neither", null to null, addLabel),
            Triple("notes only", null to "remember to ask about vacation", notesLabel),
        ).forEach { (case, details, expected) ->
            assertEquals(
                case,
                expected,
                profileSheetContactPrivateDetailsRowValue(
                    contactNickname = details.first,
                    contactNotes = details.second,
                    addNicknameAndNotesLabel = addLabel,
                    notesLabel = notesLabel,
                ),
            )
        }
    }
}
