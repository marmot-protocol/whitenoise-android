package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.state.StateRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search in an open chat keeps each loaded body's comparison forms and still finds what a plain comparison does. */
class LoadedBodySearchTest {
    private val search = LoadedBodySearch()

    /** Typing on reuses every body. Only an edited one is prepared again. */
    @Test
    fun eachBodyIsPreparedOnceUntilItsTextChanges() {
        val loaded = (1..3).associate { "id$it" to "Message $it" }
        listOf("m", "me", "mes", "mes 2", "message 2").forEach { needle ->
            loaded.forEach { (id, body) -> search.matches(id, body, needle) }
        }
        assertEquals(3, search.preparedBodies)

        assertFalse(search.matches("id1", "Edited", "message 1"))
        assertTrue(search.matches("id1", "Edited", "edit"))
        assertEquals(4, search.preparedBodies)
    }

    /** Text that left the loaded window is forgotten, and rows that stayed are not prepared again. */
    @Test
    fun onlyLoadedBodiesAreKept() {
        listOf("one", "two").forEach { assertTrue(search.matches(it, it, it)) }

        search.retain(setOf("two"))

        assertTrue(search.matches("two", "two", "two"))
        assertEquals(2, search.preparedBodies)
        assertTrue(search.matches("one", "one", "one"))
        assertEquals(3, search.preparedBodies)
    }

    /** A parsed body's links are collected once, and again only when the body is parsed again. */
    @Test
    fun linksAreCollectedOncePerParsedBody() {
        val parsed = linkedBody("https://example.com/a")
        search.matches("id", "a link", "absent")
        val links = search.webLinks("id", parsed)

        assertEquals(listOf("https://example.com/a"), links)
        assertSame(links, search.webLinks("id", parsed))
        assertEquals(listOf("https://example.com/b"), search.webLinks("id", linkedBody("https://example.com/b")))
    }

    /** Links are kept in lowercase, so a typed letter compares them as they are. */
    @Test
    fun linksAreKeptInLowercase() {
        val parsed = linkedBody("https://example.com/Some-Page")
        assertEquals(listOf("https://example.com/some-page"), search.webLinks("id", parsed))

        search.matches("id", "a link", "absent")
        val kept = search.webLinks("id", parsed)

        assertEquals(listOf("https://example.com/some-page"), kept)
        assertSame(kept, search.webLinks("id", parsed))
    }

    /** The answer equals the uncached comparison over every substring of awkward bodies, in every letter case. */
    @Test
    fun answersLikeTheUncachedComparison() {
        val bodies =
            listOf(
                "Line one\nline  two",
                "single spaced words",
                "\t tabs\t\tand \r\n breaks \u000B\u000C",
                "\u00A0no\u00A0break\u2003em\u3000wide\u00A0",
                "\u001Cfile\u001Cseparator\u0085next\u200Bzero",
                "\u0130stanbul I\u0131i \u212Aelvin \u017Fharp Stra\u00DFe \u1E9E",
                "\u03A3\u03AF\u03C3\u03C5\u03C6\u03BF\u03C2 \uD83D\uDE00 \uD801\uDC00",
                "",
                " \n ",
            )
        val needles =
            bodies.flatMapTo(linkedSetOf("ss", "k", "s", "i", "two line", "i\u0307s")) { body ->
                body.indices.flatMap { start -> (start + 1..body.length).map { body.substring(start, it) } }
            }
        // The search field's text is trimmed and lowercased first. Half an emoji cannot be typed.
        val typed = needles.map(MessageSearch::normalize).filter { it.isNotEmpty() && !it.splitsSurrogatePair() }
        typed.forEach { needle ->
            bodies.forEachIndexed { index, body ->
                val expected =
                    searchTextContains(body, needle) || ChatListMessageSearch.bodyMatches(body, needle, Int.MAX_VALUE)
                assertEquals("<$needle> in <$body>", expected, search.matches("id$index", body, needle))
            }
        }
        assertEquals(bodies.size, search.preparedBodies)
    }

    /** A parsed body that is only a link to [url]. */
    private fun linkedBody(url: String): MarkdownDocumentFfi {
        val link =
            MarkdownInlineFfi.Link(
                dest = url,
                title = null,
                children = listOf(MarkdownInlineFfi.Text("a link")),
                classification = MarkdownLinkDestinationKindFfi.WEB,
                verdict = MarkdownLinkVerdictFfi.External(url, null, emptyList()),
            )
        return StateRecords.markdown(blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(link))))
    }

    /** Whether this substring starts or ends in the middle of a character such as an emoji. */
    private fun String.splitsSurrogatePair() = first().isLowSurrogate() || last().isHighSurrogate()
}
