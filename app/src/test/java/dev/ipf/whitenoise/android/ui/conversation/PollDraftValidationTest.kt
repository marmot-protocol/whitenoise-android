package dev.ipf.whitenoise.android.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PollDraftValidationTest {
    /** Pasted formatting is normalized, and an unused final option does not block posting. */
    @Test
    fun normalizesQuestionAndOptions() {
        val result = validatePollDraft("  Where\nto eat?  ", listOf(" Soup ", "Salad\u202e", " "))
        assertNull(result.issue)
        assertEquals("Where to eat?", result.question)
        assertEquals(listOf("Soup", "Salad"), result.options)
    }

    /** The composer rejects invalid byte lengths and labels before a native call. */
    @Test
    fun rejectsInvalidDraftWithSpecificIssue() {
        assertEquals(PollDraftIssue.MISSING_QUESTION, validatePollDraft(" ", listOf("A", "B")).issue)
        assertEquals(PollDraftIssue.QUESTION_TOO_LONG, validatePollDraft("é".repeat(513), listOf("A", "B")).issue)
        assertEquals(PollDraftIssue.TOO_FEW_OPTIONS, validatePollDraft("Q", listOf("A", " ")).issue)
        assertEquals(PollDraftIssue.OPTION_TOO_LONG, validatePollDraft("Q", listOf("A", "é".repeat(129))).issue)
        assertEquals(PollDraftIssue.DUPLICATE_OPTION, validatePollDraft("Q", listOf("Café", "cafe")).issue)
    }

    /** A private key is named first, even when the draft breaks another rule or hides the key with formatting. */
    @Test
    fun rejectsPrivateKeysBeforeOtherIssues() {
        val nsec = "nsec1" + "q".repeat(58)
        val hidden = nsec.take(9) + "\u202e" + nsec.drop(9)
        assertEquals(PollDraftIssue.QUESTION_HAS_PRIVATE_KEY, validatePollDraft(nsec, listOf("A")).issue)
        assertEquals(PollDraftIssue.QUESTION_HAS_PRIVATE_KEY, validatePollDraft(hidden, listOf("A", "B")).issue)
        assertEquals(PollDraftIssue.OPTION_HAS_PRIVATE_KEY, validatePollDraft(" ", listOf(nsec, "B")).issue)
        assertEquals(
            PollDraftIssue.OPTION_HAS_PRIVATE_KEY,
            validatePollDraft("Q", listOf("A", "ncryptsec1" + "q".repeat(152))).issue,
        )
    }

    /** Public keys, links and hashes stay valid poll text. */
    @Test
    fun acceptsTextThatOnlyLooksLikeAKey() {
        val options = listOf("npub1" + "q".repeat(58), "https://example.com/nsec1", "0a".repeat(32))
        assertNull(validatePollDraft("Who is npub1" + "q".repeat(58) + "?", options).issue)
    }
}
