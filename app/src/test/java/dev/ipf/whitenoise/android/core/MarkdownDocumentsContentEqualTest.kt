package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.state.stateBNestedMarkdown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownDocumentsContentEqualTest {
    /** Two reads of the same text decode separate arrays; content equality must still hold at every level. */
    @Test
    fun independentlyDecodedDocumentsWithNestedBlocksAreContentEqual() {
        val first = stateBNestedMarkdown()
        val second = stateBNestedMarkdown()
        // Generated equals compares the arrays by identity, which is why the helper exists.
        assertNotEquals(first, second)
        assertTrue(markdownDocumentsContentEqual(first, second))
    }

    /** A gap change inside a block quote is a real change. */
    @Test
    fun nestedBlankLineDifferenceIsNotContentEqual() {
        assertFalse(markdownDocumentsContentEqual(stateBNestedMarkdown(), stateBNestedMarkdown(quoteGap = 1)))
    }

    /** A text change inside nested blocks is a real change. */
    @Test
    fun nestedTextDifferenceIsNotContentEqual() {
        assertFalse(markdownDocumentsContentEqual(stateBNestedMarkdown("one"), stateBNestedMarkdown("two")))
    }
}
