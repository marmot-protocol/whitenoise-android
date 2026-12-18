package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardDocument
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineMarkdownHydrationTest {
    /** A pre-apply parse fills only unparsed rows with the same text; edited or parsed rows stay. */
    @Test
    fun parsedRecordsFillOnlyUnparsedRowsWithTheSameText() {
        val document = eventCardDocument("note1parsed")
        val unparsed = timelineRecord("unparsed", "same")
        val edited = timelineRecord("edited", "edited since")
        val page = timelinePage(unparsed, edited)
        val parsed =
            listOf(
                unparsed.withMarkdownTokens(document),
                edited
                    .copy(plaintext = "before the edit")
                    .withMarkdownTokens(document),
            )
        val merged = page.withParsedRecords(parsed)
        val (filled, kept) = merged.messages
        assertEquals(document, filled.contentTokens)
        assertTrue("an edited row keeps its own text", kept.contentTokens.blocks.isEmpty())
        assertTrue("nothing to merge returns the same page", page.withParsedRecords(emptyList()) === page)
    }

    @Test
    fun projectedPlainMessageWithoutTokensRequestsAndroidHydration() {
        val empty = timelineRecord("confirmed", "See https://example.com")
        assertTrue(needsTimelineMarkdownHydration(empty))
        val document =
            stateBMarkdown().copy(
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(MarkdownInlineFfi.Text("See https://example.com")),
                        ),
                    ),
                blankLinesBefore = byteArrayOf(0),
            )
        val hydrated = empty.withMarkdownTokens(document)
        assertFalse(needsTimelineMarkdownHydration(hydrated))
        assertEquals(document, hydrated.contentTokens)
        assertEquals(empty.messageIdHex, hydrated.messageIdHex)
        assertEquals(empty.plaintext, hydrated.plaintext)
    }

    @Test
    fun derivedOrInvisibleTimelineRowsDoNotRequestMarkdownHydration() {
        assertFalse(needsTimelineMarkdownHydration(timelineRecord("blank", "")))
        assertFalse(needsTimelineMarkdownHydration(timelineRecord("reaction", "👍").copy(kind = 7uL)))
        val deleted = timelineRecord("deleted", "https://example.com").copy(deleted = true)
        assertFalse(needsTimelineMarkdownHydration(deleted))
    }

    @Test
    fun timelinePublishesBeforeMarkdownHydrationCompletes() =
        runTest {
            val releaseHydration = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val records = listOf(timelineRecord("confirmed", "See https://example.com"))
            val job =
                publishTimelineBeforeMarkdownHydration(
                    scope = this,
                    records = records,
                    publish = { events += "published" },
                    hydrate = { pending ->
                        events += "hydrating"
                        releaseHydration.await()
                        pending
                    },
                    applyHydrated = { events += "hydrated" },
                )
            assertEquals(listOf("published"), events)
            yield()
            assertEquals(listOf("published", "hydrating"), events)
            releaseHydration.complete(Unit)
            job?.join()
            assertEquals(listOf("published", "hydrating", "hydrated"), events)
        }

    /** Builds a sent timeline record from alice with the given id and body. */
    private fun timelineRecord(
        messageIdHex: String,
        plaintext: String,
    ): TimelineMessageRecordFfi =
        stateBTimelineRecord().copy(
            messageIdHex = messageIdHex,
            direction = "sent",
            groupIdHex = "group",
            sender = "alice",
            plaintext = plaintext,
            reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
        )
}
