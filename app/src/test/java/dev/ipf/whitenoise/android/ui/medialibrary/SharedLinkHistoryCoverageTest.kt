package dev.ipf.whitenoise.android.ui.medialibrary

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineThreadRefFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.update
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdCode
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdImage
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedLinkHistoryCoverageTest {
    /** The first visible page can render while an older read is suspended. */
    @Test
    fun publishesVerifiedLinksBeforeAnOlderPageReturns() =
        runTest {
            val olderPageStarted = CompletableDeferred<Unit>()
            val releaseOlderPage = CompletableDeferred<Unit>()
            val firstRows = CompletableDeferred<List<SharedHistoryLink>>()
            val tokens = mdParagraphDoc(mdAutolink("https://example.com/page"))
            val newest = record(GROUP, "03", 30uL).copy(contentTokens = tokens)
            val hidden = record(GROUP, "02", 20uL).copy(contentTokens = tokens)
            val older = record(GROUP, "01", 10uL).copy(contentTokens = tokens)
            val read =
                async {
                    readSharedLinkHistory(
                        GROUP,
                        setOf("02"),
                        nowSeconds = { 100uL },
                        onFirstLinks = { firstRows.complete(it) },
                    ) { query ->
                        if (query.before == null) {
                            page(hidden, newest, hasMore = true)
                        } else {
                            assertEquals(20uL, query.before)
                            assertEquals("02", query.beforeMessageId)
                            olderPageStarted.complete(Unit)
                            releaseOlderPage.await()
                            page(older)
                        }
                    }
                }

            olderPageStarted.await()
            assertTrue(firstRows.isCompleted)
            assertFalse(read.isCompleted)
            assertEquals(listOf("03"), firstRows.await().map { it.entry.messageIdHex })
            releaseOlderPage.complete(Unit)
            assertEquals(listOf("03", "01"), read.await().map { it.entry.messageIdHex })
        }

    /** A page with withdrawn links can yield to an eligible page before the history ends. */
    @Test
    fun offersLaterPageWhenFirstLinksCannotBePresented() =
        runTest {
            val tokens = mdParagraphDoc(mdAutolink("https://example.com/page"))
            val newest = record(GROUP, "03", 30uL).copy(contentTokens = tokens)
            val replacement = record(GROUP, "02", 20uL).copy(contentTokens = tokens)
            val oldest = record(GROUP, "01", 10uL).copy(contentTokens = tokens)
            val offered = mutableListOf<List<String>>()
            val links =
                readSharedLinkHistory(
                    GROUP,
                    emptySet(),
                    nowSeconds = { 100uL },
                    onFirstLinks = { rows ->
                        val ids = rows.map { it.entry.messageIdHex }
                        offered.add(ids)
                        "02" in ids
                    },
                ) { query ->
                    when (query.beforeMessageId) {
                        null -> page(newest, hasMore = true)
                        "03" -> page(replacement, hasMore = true)
                        else -> {
                            assertEquals(listOf(listOf("03"), listOf("03", "02")), offered)
                            page(oldest)
                        }
                    }
                }
            assertEquals(listOf("03", "02", "01"), links.map { it.entry.messageIdHex })
        }

    /** A probe traverses pages with no links and recognizes every supported web destination. */
    @Test
    fun findsOlderTypedLinksAfterAnEmptyPageAtTheSameTimestamp() =
        runTest {
            val link = "https://example.com/older"
            val image = "https://example.com/photo.jpg"
            val inlineImage = "https://example.com/embedded.webp"
            val code = mdCode("https://example.com/code")
            val labeled =
                linkFixture(
                    dest = link,
                    title = null,
                    children = listOf(mdText("Read this")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                    verdict =
                        MarkdownLinkVerdictFfi.External(
                            link,
                            null,
                            listOf(MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL),
                        ),
                )
            val old =
                record(GROUP, "03", 20uL).copy(
                    contentTokens =
                        mdDoc(
                            mdParagraph(labeled, mdAutolink(link), mdAutolink(image), code),
                            MarkdownBlockFfi.Details(
                                listOf(mdAutolink("www.example.com/bare", MarkdownAutolinkKindFfi.WWW)),
                                false,
                                listOf(mdParagraph(mdImage(inlineImage))),
                                byteArrayOf(),
                            ),
                        ),
                )
            val queries = mutableListOf<TimelineMessageQueryFfi>()
            val links =
                readSharedLinkHistory(GROUP, emptySet(), nowSeconds = { 100uL }, stopAfterFirstMatch = true) { query ->
                    queries += query
                    if (queries.size == 1) {
                        page(record(GROUP, "04", 20uL), record(GROUP, "05", 30uL), hasMore = true)
                    } else {
                        page(old, hasMore = true)
                    }
                }

            assertEquals(listOf(null, "04"), queries.map { it.beforeMessageId })
            assertEquals(listOf(null, 20uL), queries.map { it.before })
            assertTrue(queries.all { it.groupIdHex == GROUP && it.searchWallClock && it.search == null })
            assertEquals(
                listOf(link, image, "https://www.example.com/bare", inlineImage),
                links.map { it.entry.url },
            )
            assertTrue(links.all { it.entry.messageIdHex == "03" })
            assertEquals(
                listOf(MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL),
                links
                    .first()
                    .entry.verdict
                    ?.confirmationReasons,
            )
        }

    /** Hidden and invalid rows stay out even when history is returned under its canonical successor ID. */
    @Test
    fun excludesUnavailableRowsAndRefusedDestinations() =
        runTest {
            val tokens = mdParagraphDoc(mdAutolink("https://example.com/page"))
            val refused = mdParagraphDoc(mdAutolink("https://example.com@evil.example/path"))
            val links =
                readSharedLinkHistory(
                    GROUP,
                    setOf("FF"),
                    nowSeconds = { 100uL },
                    readCanonicalHides = { setOf("06") },
                ) {
                    page(
                        record(GROUP, "01", 1uL).copy(contentTokens = refused),
                        record(GROUP, "02", 2uL, deleted = true).copy(contentTokens = tokens),
                        record(GROUP, "03", 3uL, invalidation = "branch").copy(contentTokens = tokens),
                        record(GROUP, "04", 4uL, expiresAt = 100uL).copy(contentTokens = tokens),
                        record(GROUP, "05", 5uL, kind = 7uL).copy(contentTokens = tokens),
                        record("successor", "06", 6uL).copy(contentTokens = tokens),
                        record(GROUP, "ff", 7uL).copy(contentTokens = tokens),
                        record("successor", "08", 8uL, expiresAt = 101uL).copy(contentTokens = tokens),
                    )
                }

            assertEquals(listOf("08"), links.map { it.entry.messageIdHex })
            assertEquals(101uL, links.single().expiresAt)
        }

    /** Agent-authored task replies can share links without a jump into the main transcript. */
    @Test
    fun keepsAgentThreadLinksWithoutAChatTranscriptDestination() =
        runTest {
            val tokens = mdParagraphDoc(mdAutolink("https://example.com/page"))
            val reply =
                record(GROUP, "01", 1uL, kind = THREAD_MESSAGE_KIND).copy(
                    thread = TimelineThreadRefFfi("task", "task"),
                    tags = listOf(MessageTagFfi(listOf("K", AgentItemReader.ITEM_KIND.toString()))),
                    contentTokens = tokens,
                )
            val agentReply =
                reply.copy(
                    messageIdHex = "02",
                    timelineAt = 2uL,
                    tags = reply.tags + MessageTagFfi(listOf("P", reply.sender)),
                )
            val links = readSharedLinkHistory(GROUP, emptySet(), nowSeconds = { 100uL }) { page(reply, agentReply) }
            assertEquals(
                listOf("02" to false, "01" to true),
                links.map { it.entry.messageIdHex to it.entry.hasTranscriptDestination },
            )
        }

    /** A malformed continuing native page reports failure instead of entering a loop. */
    @Test
    fun repeatedCursorFailsInsteadOfReportingCompleteHistory() =
        runTest {
            var reads = 0
            val failure =
                runCatching {
                    readSharedLinkHistory(GROUP, emptySet(), nowSeconds = { 100uL }) {
                        reads++
                        page(record(GROUP, "01", 1uL), hasMore = true)
                    }
                }

            assertEquals(2, reads)
            assertTrue(failure.exceptionOrNull() is IllegalStateException)
        }

    /** A link removed by an edit must be rechecked even when the update no longer has a link. */
    @Test
    fun onlyRelevantProjectionEventsWakeTheHistoryRead() {
        val edited = TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED
        val link = record(GROUP, "01", 1uL).copy(contentTokens = mdParagraphDoc(mdAutolink("https://example.com")))
        val text = record(GROUP, "01", 1uL)
        val removal = TimelineMessageChangeFfi.Remove("02", TimelineRemoveReasonFfi.entries.first())
        val changes = projection(TimelineMessageChangeFfi.Upsert(edited, text), removal)
        val posted = projection(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, link))
        val plain = projection(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, text))
        val receipt = projection(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.RECEIPT_CHANGED, link))
        assertEquals(setOf("01", "02"), invalidatedSharedLinkMessages(changes, "owner", GROUP))
        assertEquals(setOf("01"), invalidatedSharedLinkMessages(posted, "owner", GROUP))
        assertEquals(emptySet<String>(), invalidatedSharedLinkMessages(projection(), "owner", GROUP))
        assertNull(invalidatedSharedLinkMessages(plain, "owner", GROUP))
        assertNull(invalidatedSharedLinkMessages(receipt, "owner", GROUP))
        assertNull(invalidatedSharedLinkMessages(changes, "another-account", GROUP))
        assertNull(invalidatedSharedLinkMessages(changes, "owner", "another-group"))
    }

    /** Wrap a projected row with the account and chat that own the update. */
    private fun projection(vararg changes: TimelineMessageChangeFfi) =
        MarmotEventFfi.ProjectionUpdated(RuntimeProjectionUpdateFfi("ff".repeat(32), "owner", update(GROUP, *changes)))

    /** Present records in native oldest-first order for each history page. */
    private fun page(
        vararg rows: TimelineMessageRecordFfi,
        hasMore: Boolean = false,
    ) = TimelinePageFfi(rows.toList(), hasMoreBefore = hasMore, hasMoreAfter = false)

    private companion object {
        const val GROUP = "chat"
    }
}
