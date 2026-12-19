package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.StoreReader
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.controller
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.isAttachmentCandidateRead
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.searchAttachment
import dev.ipf.whitenoise.android.ui.linkFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSharedContentCoverageTest {
    /** Captions and accepted filenames across types share chronological, scoped, deduplicated results. */
    @Test
    fun captionAndFilenameHitsShareOneOrderedBoundedHistory() =
        runTest {
            val noise =
                List(220) { index ->
                    record("g1", "noise-$index", at = 100uL + index.toULong(), text = "")
                        .copy(media = listOf(searchAttachment("unrelated.png", "image/png")))
                }
            val attachments =
                listOf(
                    record("g1", "image", at = 50uL, text = "")
                        .copy(media = listOf(searchAttachment("Report.png", "image/png"))),
                    record("g1", "shared-id", at = 40uL, text = "report in motion")
                        .copy(media = listOf(searchAttachment("Report.mp4", "video/mp4"))),
                    record("g2", "shared-id", at = 40uL, text = "")
                        .copy(media = listOf(searchAttachment("Report.ogg", "audio/ogg"))),
                    record("g1", "file", at = 35uL, text = "plain caption").copy(
                        media =
                            listOf(
                                searchAttachment("photo.jpg", "image/jpeg"),
                                searchAttachment("Report.pdf", "application/pdf", index = 1u),
                            ),
                    ),
                    record("g2", "caption", at = 30uL, text = "report overview"),
                )
            val store = StoreReader(noise + attachments + invisibleAttachments() + emojiArtwork())
            val search = controller(store, hidden = { setOf("HIDDEN") })
            search.search(GlobalSearchResultsQuery(needle = "RePoRt", groups = setOf("g1", "g2")))
            advanceUntilIdle()
            assertTrue(store.rowsReturned <= GLOBAL_SEARCH_BATCH_ROWS)
            repeat(10) {
                if (!search.state.endReached) {
                    val before = store.rowsReturned
                    search.loadMore()
                    advanceUntilIdle()
                    assertTrue(store.rowsReturned - before <= GLOBAL_SEARCH_BATCH_ROWS)
                }
            }
            assertTrue(search.state.endReached)
            assertTrue(store.filenameCandidateQueries.any { it.before != null })
            val results = search.state.results
            assertEquals(
                listOf("g1:image", "g2:shared-id", "g1:shared-id", "g1:file", "g2:caption"),
                results.map { it.key },
            )
            assertEquals(
                listOf("Report.png", "Report.ogg", "report in motion", "Report.pdf", "report overview"),
                results.map { it.snippet.text },
            )
            assertTrue(
                results.all {
                    it.snippet.text
                        .substring(it.snippet.highlightStart, it.snippet.highlightEnd)
                        .equals("report", true)
                },
            )
            assertEquals(GlobalSearchResultAttachmentKind.FILE, results[3].attachment?.kind)
        }

    /** Newer filename candidates must not delay an already verified message match. */
    @Test
    fun showsABodyMatchBeforeTheFilenameScanCrossesItsAutomaticLimit() =
        runTest {
            val noise =
                List(750) { index ->
                    record("g1", "noise-$index", 10uL + index.toULong(), text = "")
                        .copy(media = listOf(searchAttachment("unrelated.pdf", "application/pdf")))
                }
            val filename =
                record("g1", "filename", 5uL, text = "")
                    .copy(media = listOf(searchAttachment("report.pdf", "application/pdf")))
            val store = StoreReader(noise + filename + record("g1", "body", 1uL, text = "report"))
            val (reader, filenameRead) = holdFilenameReads(store)
            val search = controller(reader)
            val query = GlobalSearchResultsQuery("report")
            search.search(query)
            advanceUntilIdle()

            assertEquals(1, store.filenameCandidateQueries.size)
            assertEquals(listOf("body"), search.shownState(query)?.results?.map { it.messageIdHex })
            assertEquals(0, search.state.batches)
            assertEquals(null, search.state.nextCursor)
            assertTrue(search.state.seenKeys.isEmpty())

            filenameRead.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("body"), search.state.results.map { it.messageIdHex })
            assertTrue(store.rowsReturned <= GLOBAL_SEARCH_BATCH_ROWS)
            assertTrue(!search.state.endReached)
            repeat(10) {
                search.loadMore()
                advanceUntilIdle()
            }
            assertTrue(search.state.endReached)
            assertEquals(listOf("filename", "body"), search.state.results.map { it.messageIdHex })
        }

    @Test
    fun dropsEarlyBodyMatchesOnWithdrawalAndReadsThemAgainAfterReturn() =
        runTest {
            val store = StoreReader(listOf(record("g1", "body", 1uL, text = "report")))
            val (reader, filenameRead) = holdFilenameReads(store)
            val search = controller(reader)
            val query = GlobalSearchResultsQuery("report")
            search.search(query)
            advanceUntilIdle()
            assertEquals(listOf("g1:body"), search.shownState(query)?.results?.map { it.key })

            search.reportChanged(GlobalSearchKeyChanges(removed = setOf("g1:body")))
            search.revoke()
            assertEquals(emptyList<String>(), search.shownState(query)?.results?.map { it.key })

            search.detach()
            assertEquals(null, search.shownState(query))
            search.reportChanged(GlobalSearchKeyChanges(restored = setOf("g1:body")))
            search.search(query)
            advanceUntilIdle()
            assertEquals(2, store.queries.size)
            assertEquals(listOf("g1:body"), search.shownState(query)?.results?.map { it.key })

            filenameRead.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("g1:body"), search.state.results.map { it.key })
        }

    @Test
    fun keepsTheReturnedAnchorGuardedThroughFirstFilenameFailureAndRetry() =
        runTest {
            val store = StoreReader(listOf(record("g1", "body", 1uL, text = "report")))
            val filenameRead = CompletableDeferred<Unit>()
            var holdFilenameRead = true
            val reader =
                GlobalSearchTimelineReader { pageQuery ->
                    store.page(pageQuery).also {
                        if (holdFilenameRead && pageQuery.isAttachmentCandidateRead()) filenameRead.await()
                    }
                }
            val search = controller(reader)
            val query = GlobalSearchResultsQuery("report")
            search.search(query)
            advanceUntilIdle()
            search.detach()
            search.search(query)
            advanceUntilIdle()

            assertEquals(listOf("g1:body"), search.shownState(query)?.results?.map { it.key })
            assertTrue(search.state.awaitingFirstBatch)
            filenameRead.completeExceptionally(IllegalStateException("Filename scan failed"))
            advanceUntilIdle()

            assertTrue(search.state.failed)
            assertTrue(search.state.awaitingFirstBatch)
            assertEquals(null, search.state.nextCursor)
            assertTrue(search.state.seenKeys.isEmpty())

            holdFilenameRead = false
            search.retry()
            advanceUntilIdle()
            assertEquals(1, search.state.batches)
            assertEquals(listOf("g1:body"), search.state.results.map { it.key })
            assertTrue(!search.state.awaitingFirstBatch)
        }

    /** Holds candidates after the store read and before the result page can merge. */
    private fun holdFilenameReads(store: StoreReader): Pair<GlobalSearchTimelineReader, CompletableDeferred<Unit>> {
        val gate = CompletableDeferred<Unit>()
        val reader =
            GlobalSearchTimelineReader { query ->
                store.page(query).also { if (query.isAttachmentCandidateRead()) gate.await() }
            }
        return reader to gate
    }

    /** A canonical www query finds the link but excludes identical text inside a code span. */
    @Test
    fun linksFilterUsesTypedDestinationsAndAcceptsCanonicalSearchForBareWww() =
        runTest {
            val raw = "www.example.org/old"
            val store =
                StoreReader(
                    listOf(
                        record("g1", "code", at = 20uL, text = "`$raw`")
                            .copy(contentTokens = document(MarkdownInlineFfi.Code(raw))),
                        record("g1", "link", at = 10uL, text = raw).copy(
                            contentTokens =
                                document(
                                    autolinkFixture(
                                        raw,
                                        MarkdownAutolinkKindFfi.WWW,
                                        MarkdownLinkDestinationKindFfi.WEB,
                                    ),
                                ),
                        ),
                    ),
                )
            val search = controller(store)
            val needle = "https://$raw"
            search.search(
                GlobalSearchResultsQuery(
                    needle,
                    constraints = MessageSearchConstraints(contentKinds = setOf(GlobalSearchContentKind.LINKS)),
                ),
            )
            advanceUntilIdle()
            assertEquals(null, store.queries.single().search)
            val result = search.state.results.single()
            assertEquals("g1:link", result.key)
            assertEquals(needle, result.snippet.text)
        }

    /** Copied canonical link destinations can differ from the raw stored URL. */
    @Test
    fun findsTheDisplayedUrlAndHostPathFragmentInAllResults() =
        runTest {
            val copied = "https://example.net/"
            val link =
                linkFixture(
                    dest = copied,
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("Label")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                )
            val row =
                record("g1", "canonical", at = 5uL, text = "[Label](https://example.net:443)")
                    .copy(contentTokens = document(link))
            val search = controller(StoreReader(listOf(row)))
            for (query in listOf(copied, "example.net/")) {
                search.search(GlobalSearchResultsQuery(query))
                advanceUntilIdle()
                val result = search.state.results.single()
                assertEquals("g1:canonical", result.key)
                assertEquals(copied, result.snippet.text)
            }
        }

    /** Only the first exhausted plaintext read is needed while scanning unrelated newer attachments. */
    @Test
    fun keepsAnOlderBodyHitWhileTheAttachmentLaneAdvances() =
        runTest {
            val file = searchAttachment("other.pdf", "application/pdf")
            val newer = (2uL..5uL).map { record("g1", "file-$it", it, text = "").copy(media = listOf(file)) }
            val store = StoreReader(newer + record("g1", "text", 1uL, text = "find me"))
            val read = searchTimelinePages(store, GlobalSearchResultsQuery("find me"))
            var cursor: GlobalSearchCursor? = null
            val messages = mutableListOf<String>()
            do {
                val page = read(cursor, 2u)
                messages += page.rows.sortedByDescending { it.globalSearchCursor() }.map { it.messageIdHex }
                cursor = page.rows.minOfOrNull { it.globalSearchCursor() }
            } while (page.hasMoreBefore)
            assertEquals(1, store.queries.size)
            assertEquals(listOf("file-5", "file-4", "file-3", "file-2", "text"), messages)
        }

    /** Wrap an inline in a typed native document. */
    private fun document(inline: MarkdownInlineFfi): MarkdownDocumentFfi =
        MarkdownDocumentFfi(listOf(MarkdownBlockFfi.Paragraph(listOf(inline))), false, byteArrayOf())

    /** An emoji-only MIME attachment with an otherwise matching name. */
    private fun emojiArtwork(): TimelineMessageRecordFfi {
        val url = "https://example.org/emoji"
        val locator = MediaLocatorFfi("blossom", url)
        val media = StateRecords.attachmentReference("Report.png", "image/png", locators = listOf(locator))
        return record("g1", "emoji", at = 55uL, text = "hello :custom:").copy(
            media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, media)),
            tags = listOf(MessageTagFfi(Nip30Emoji.tag("custom", url))),
        )
    }

    /** Candidate rows a search must hide. */
    private fun invisibleAttachments() =
        listOf(
            record("outside", "photo", at = 90uL, text = ""),
            record("g1", "hidden", at = 80uL, text = ""),
            record("g1", "deleted", at = 75uL, text = "", deleted = true),
            record("g1", "expired", at = 70uL, text = "", expiresAt = 71uL),
            record("g1", "invalidated", at = 65uL, text = "", invalidation = "LosingBranch"),
        ).map { it.copy(media = listOf(searchAttachment("Report.png", "image/png"))) } +
            record("g1", "rejected", at = 60uL, text = "").copy(
                media =
                    listOf(
                        MediaAttachmentOutcomeFfi.Rejected(
                            0u,
                            MediaAttachmentRejectionFfi(
                                MediaAttachmentRejectionKindFfi.INVALID_STRUCTURE,
                                "Report.png",
                            ),
                        ),
                    ),
            )
}
