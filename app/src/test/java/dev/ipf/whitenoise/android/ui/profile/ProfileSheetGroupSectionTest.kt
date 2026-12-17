package dev.ipf.whitenoise.android.ui.profile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The latest-message row leaves the sheet only while it still describes the open profile (#4892). */
class ProfileSheetGroupSectionTest {
    @Test fun openRequiresCurrentPresentationContextFoundMessageAndGroupRow() {
        assertTrue(canOpen(found = FOUND))
        assertFalse(canOpen(isCurrent = false, found = FOUND))
        assertFalse(canOpen(contextMatches = false, found = FOUND))
        assertFalse(canOpen(hasGroupRow = false, found = FOUND))
        assertFalse(canOpen(messageIdHex = OTHER_MESSAGE_ID, found = FOUND))
        assertFalse(canOpen(found = LOADING))
        assertFalse(canOpen(found = ProfileGroupLastMessageUiState.Exhausted))
        assertFalse(canOpen(found = ProfileGroupLastMessageUiState.Unavailable))
    }

    private fun canOpen(
        isCurrent: Boolean = true,
        contextMatches: Boolean = true,
        hasGroupRow: Boolean = true,
        messageIdHex: String = FOUND_ID,
        found: ProfileGroupLastMessageUiState,
    ): Boolean =
        canOpenProfileLastMessage(
            isCurrent = isCurrent,
            contextMatches = contextMatches,
            state = found,
            messageIdHex = messageIdHex,
            hasGroupRow = hasGroupRow,
        )

    private companion object {
        const val FOUND_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val OTHER_MESSAGE_ID = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        val FOUND = ProfileGroupLastMessageUiState.Found(FOUND_ID, "hello", 1_700_000_000uL)
        val LOADING = ProfileGroupLastMessageUiState.Loading
    }
}
