package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MDK Markdown documents carry `ByteArray` blank-line runs, so generated `==` on any record holding one compares
 * by reference and never matches a reread copy. The timeline render-equality and chat-row fold sites must compare
 * Markdown by content (#5655).
 */
class MarkdownRereadEqualityCoverageTest {
    /** Timeline render equality compares body and reply-preview Markdown through the content helper. */
    @Test
    fun timelineRenderEqualityComparesMarkdownByContent() {
        val source = mainSource("state/TimelineRecordRenderEquality.kt")
        val body = source.expressionFunction("timelineRecordBodyEqual")
        assertTrue(
            "record Markdown must use markdownDocumentsContentEqual",
            "markdownDocumentsContentEqual(a.contentTokens, b.contentTokens)" in body,
        )
        assertTrue(
            "reply previews must use replyPreviewsRenderEqual",
            "replyPreviewsRenderEqual(a.replyPreview, b.replyPreview)" in body,
        )
        assertTrue(
            "reply preview Markdown must use markdownDocumentsContentEqual",
            "markdownDocumentsContentEqual(a.contentTokens, b.contentTokens)" in
                source.expressionFunction("replyPreviewsRenderEqual"),
        )
        assertFalse(
            "generated == on a Markdown-bearing field compares its ByteArray by reference",
            Regex("""\b(contentTokens|replyPreview)\s*[!=]=""").containsMatchIn(source),
        )
    }

    /** Chat-row folds reuse held Markdown before the `folded == current` and row-replacement checks. */
    @Test
    fun chatRowFoldsReuseContentEqualMarkdown() {
        val source = mainSource("state/ChatsControllerRows.kt")
        assertEquals(
            "both foldChatRow branches with a held row must reuse its Markdown",
            2,
            Regex("""\brow\.reusingMarkdownOf\(current\)""").findAll(source.functionBody("foldChatRow")).count(),
        )
        assertTrue(
            "replaceChatRows must reuse the previous row's Markdown",
            "row = row.reusingMarkdownOf(previous)," in source.functionBody("replaceChatRows"),
        )
    }

    /** The text of an expression-bodied function, up to the blank line that ends it. */
    private fun String.expressionFunction(name: String): String {
        val start = indexOf("fun $name(")
        require(start >= 0) { "Missing function $name" }
        val end = indexOf("\n\n", start)
        return if (end < 0) substring(start) else substring(start, end)
    }
}
