package dev.ipf.whitenoise.android.ui

import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.sp
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MarkdownInlineTextTest {
    private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)
    private val linkStyle = SpanStyle(textDecoration = TextDecoration.Underline)

    private fun build(inlines: List<MarkdownInlineFfi>) = markdownInlinesToAnnotatedString(inlines, codeStyle, linkStyle)

    @Test fun plainTextAndBreaksConcatenate() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Text("first"),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Text("second"),
                    MarkdownInlineFfi.HardBreak,
                    MarkdownInlineFfi.Text("third"),
                ),
            )
        assertEquals("first\nsecond\nthird", annotated.text)
        assertTrue(annotated.spanStyles.isEmpty())
    }

    @Test fun inlineRenderingStopsAtSiblingBreadthCap() {
        val annotated =
            build(
                List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownInlineFfi.Text("x") } +
                    MarkdownInlineFfi.Text("never"),
            )
        assertEquals("x".repeat(MARKDOWN_MAX_CONTAINER_SIBLINGS), annotated.text)
    }

    @Test fun plainTextStripsUnsafeBidiAndInvisibleControls() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Text("pay\u202Ecod.exe\u200B"),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Code("sha\u2066-256"),
                    MarkdownInlineFfi.Text(" "),
                    MarkdownInlineFfi.Autolink(
                        "https://example.com/\u202Egpj.exe",
                        MarkdownAutolinkKindFfi.URI,
                        MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        assertEquals("paycod.exe\nsha-256 https://example.com/gpj.exe", annotated.text)
    }

    @Test fun strongAppliesBoldOverItsRange() {
        val annotated =
            build(
                listOf(MarkdownInlineFfi.Text("a "), MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bold")))),
            )
        assertEquals("a bold", annotated.text)
        val range = annotated.spanStyles.single()
        assertEquals(FontWeight.Bold, range.item.fontWeight)
        assertEquals(2, range.start)
        assertEquals(6, range.end)
    }

    @Test fun emphasisNestedInsideStrongStacksBothStyles() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Strong(
                        listOf(
                            MarkdownInlineFfi.Text("very "),
                            MarkdownInlineFfi.Emph(listOf(MarkdownInlineFfi.Text("nested"))),
                        ),
                    ),
                ),
            )
        assertEquals("very nested", annotated.text)
        val bold = annotated.spanStyles.first { it.item.fontWeight == FontWeight.Bold }
        assertEquals(0, bold.start)
        assertEquals(11, bold.end)
        val italic = annotated.spanStyles.first { it.item.fontStyle == FontStyle.Italic }
        assertEquals(5, italic.start)
        assertEquals(11, italic.end)
    }

    @Test fun strikethroughAppliesLineThrough() {
        val annotated = build(listOf(MarkdownInlineFfi.Strikethrough(listOf(MarkdownInlineFfi.Text("gone")))))
        assertEquals("gone", annotated.text)
        assertEquals(
            TextDecoration.LineThrough,
            annotated.spanStyles
                .single()
                .item.textDecoration,
        )
    }

    @Test fun inlineCodeUsesTheProvidedCodeStyle() {
        val annotated = build(listOf(MarkdownInlineFfi.Text("run "), MarkdownInlineFfi.Code("ls -la")))
        assertEquals("run ls -la", annotated.text)
        val range = annotated.spanStyles.single()
        assertEquals(FontFamily.Monospace, range.item.fontFamily)
        assertEquals(4, range.start)
        assertEquals(10, range.end)
    }

    @Test fun httpLinkCarriesConfirmAnnotationAndLinkStyle() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "https://example.com/page",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("example")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        assertEquals("example", annotated.text)
        // Any labeled link whose visible text is not the URL itself routes
        // through the destination confirmation dialog (#5074).
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(CONFIRM_LINK_TAG_PREFIX + "https://example.com/page", (link.item as LinkAnnotation.Clickable).tag)
        assertEquals(0, link.start)
        assertEquals(7, link.end)
    }

    @Test fun hostShapedLabelMismatchingTheDestinationRoutesThroughConfirmation() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "https://evil.example/phish",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("https://your-bank.example/login")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        val confirm = link.item as LinkAnnotation.Clickable
        assertEquals(CONFIRM_LINK_TAG_PREFIX + "https://evil.example/phish", confirm.tag)
    }

    @Test fun labeledUrlWithNonAsciiPathOnAsciiHostRoutesThroughConfirmation() {
        for (url in listOf("https://example.com/a\u2800b", "https://example.com/caf\u00E9")) {
            val annotated =
                build(
                    listOf(
                        MarkdownInlineFfi.Link(
                            dest = url,
                            title = null,
                            children = listOf(MarkdownInlineFfi.Text(url)),
                            classification = MarkdownLinkDestinationKindFfi.WEB,
                        ),
                    ),
                )
            val link = annotated.getLinkAnnotations(0, annotated.length).single()
            assertTrue("non-ASCII path on ASCII host must confirm: $url", link.item is LinkAnnotation.Clickable)
            assertEquals(CONFIRM_LINK_TAG_PREFIX + url, (link.item as LinkAnnotation.Clickable).tag)
        }
    }

    @Test fun truthfulUrlLabelOpensDirectly() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "https://myblog.example/post",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("https://myblog.example/post")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("https://myblog.example/post", (link.item as LinkAnnotation.Url).url)
    }

    /** Long received labels confirm without a backtracking scan, so one message cannot stall the chat. */
    @Test(timeout = 5_000)
    fun longLinkLabelsConfirmWithoutScanning() {
        for (label in listOf(":".repeat(60_000), "a-".repeat(30_000), "word ".repeat(12_000))) {
            assertTrue(shouldConfirmMarkdownLink(label, "https://example.com"))
        }
        val exact512 = "https://example.com/" + "a".repeat(512 - "https://example.com/".length)
        assertFalse(shouldConfirmMarkdownLink(exact512, exact512))
        assertTrue(shouldConfirmMarkdownLink(exact512 + "a", exact512 + "a"))
    }

    @Test fun spoofPredicateCoversTheLabelShapes() {
        // Plain-word labels hide the real destination and must confirm (#5074).
        assertTrue(shouldConfirmMarkdownLink("Verify your device", "https://phish.example"))
        assertTrue(shouldConfirmMarkdownLink("my blog", "https://myblog.example"))
        assertTrue(shouldConfirmMarkdownLink("see e.g. the docs, v1.2.3", "https://docs.example"))
        assertTrue(shouldConfirmMarkdownLink("Docs · API", "https://docs.example"))
        assertTrue(shouldConfirmMarkdownLink("Docs\t·\tAPI", "https://docs.example"))
        assertTrue(shouldConfirmMarkdownLink("News · Docs · API", "https://docs.example"))
        assertTrue(shouldConfirmMarkdownLink("Read our café.", "https://cafe.example"))
        assertTrue(shouldConfirmMarkdownLink("Read our café. More", "https://cafe.example"))
        // Host-only or path-omitting labels do not show the full URL and must confirm.
        assertTrue(shouldConfirmMarkdownLink("bank.example", "https://bank.example/2fa"))
        assertTrue(shouldConfirmMarkdownLink("bank.example", "https://www.bank.example/2fa"))
        assertTrue(shouldConfirmMarkdownLink("www.bank.example", "https://bank.example/2fa"))
        assertTrue(shouldConfirmMarkdownLink("bank.example", "https://login.bank.example/2fa"))
        assertTrue(shouldConfirmMarkdownLink("github.io", "https://evil.github.io/phish"))
        assertTrue(shouldConfirmMarkdownLink("example.com", "https://phish.example.com"))
        assertTrue(shouldConfirmMarkdownLink("bank.example", "https://evil-bank.example/2fa"))
        assertTrue(shouldConfirmMarkdownLink("192.168.1.1", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("report.pdf", "https://files.example/report.pdf"))
        // Homoglyph/IDN-shaped labels and non-whitespace-flanked dot confusables confirm.
        assertTrue(shouldConfirmMarkdownLink("\u0430\u0440\u0440\u04cf\u0435.com", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://\u0430pple.com", "https://xn--pple-43d.com"))
        assertTrue(shouldConfirmMarkdownLink("https://xn--pple-43d.com/login", "https://xn--pple-43d.com/login"))
        assertTrue(shouldConfirmMarkdownLink("https://sub.xn--p1ai:8443/login", "https://sub.xn--p1ai:8443/login"))
        assertTrue(shouldConfirmMarkdownLink("bank·example", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("bank·example", "https://bank.example"))
        assertTrue(shouldConfirmMarkdownLink("192·168·1·1", "https://evil.example"))
        assertNonWhitespaceFlankedDotConfusablesConfirm()
        // Scheme downgrades, scheme mismatches, and path differences must confirm.
        assertTrue(shouldConfirmMarkdownLink("https://example.com", "http://example.com"))
        assertTrue(shouldConfirmMarkdownLink("HTTPS://example.com/login", "http://example.com/login"))
        assertTrue(shouldConfirmMarkdownLink("http://example.com", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com", "https://example.com/login"))
        assertFalse(shouldConfirmMarkdownLink("https://example.com/login", "https://example.com/login"))
        assertFalse(shouldConfirmMarkdownLink("HTTPS://EXAMPLE.COM/login", "https://example.com/login"))
        // Explicit port mismatches and omitted non-default destination ports must confirm.
        assertTrue(shouldConfirmMarkdownLink("https://example.com:8443", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com:8443", "https://example.com:9443"))
        assertTrue(shouldConfirmMarkdownLink("example.com:80", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com", "https://example.com:8443"))
        assertTrue(shouldConfirmMarkdownLink("example.com", "https://example.com:8443"))
        assertTrue(shouldConfirmMarkdownLink("my blog", "https://example.com:8443"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com:8443", "https://example.com:8443/api"))
        assertTrue(shouldConfirmMarkdownLink("example.com:8443", "https://example.com:8443/api"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com:443", "https://example.com/api"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com", "https://example.com:443/api"))
        assertFalse(shouldConfirmMarkdownLink("https://example.com:8443/api", "https://example.com:8443/api"))
        // Invisible characters inside a label always fail closed.
        assertTrue(shouldConfirmMarkdownLink("bank\u200B.example", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("bank\u200B.example", "https://bank.example"))
        // IPv6-shaped labels confirm unless the exact bracketed URL matches.
        assertTrue(shouldConfirmMarkdownLink("2001:db8::1", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("[::1] local", "https://evil.example"))
        assertFalse(shouldConfirmMarkdownLink("https://[2001:db8::1]/a", "https://[2001:db8::1]/a"))
        // Non-http destinations keep confirming.
        assertTrue(shouldConfirmMarkdownLink("support", "mailto:evil@evil.example"))
        assertTrue(shouldConfirmMarkdownLink("mailto:user@example.com", "mailto:user@example.com"))
    }

    /** Underscore boundaries, alphanumeric TLDs, single-label scheme hosts, and ZWNJ/ZWJ-split schemes confirm. */
    @Test fun spoofPredicateClosesBoundarySingleLabelAndZeroWidthBypasses() {
        // Underscore boundaries around host tokens or scheme authorities must confirm.
        assertTrue(shouldConfirmMarkdownLink("https://apple.com_", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://apple.com_", "https://apple.com"))
        assertTrue(shouldConfirmMarkdownLink("_apple.com", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("apple.com_", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("_192.168.1.1", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("192.168.1.1_", "https://evil.example"))
        // Alphanumeric final labels (lookalike TLDs, punycode) must confirm on host mismatch.
        assertTrue(shouldConfirmMarkdownLink("https://apple.com1/login", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("apple.com1/login", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://apple.xn--p1ai/login", "https://evil.example"))
        // Single-label hosts after scheme:// (e.g. localhost) must confirm when destination differs.
        assertTrue(shouldConfirmMarkdownLink("https://localhost/admin", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://intranet/login", "https://evil.example"))
        assertFalse(shouldConfirmMarkdownLink("https://localhost/admin", "https://localhost/admin"))
        // Embedded userinfo or empty authority in a scheme-bearing label must confirm.
        assertTrue(shouldConfirmMarkdownLink("https://apple.com@evil.example", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://", "https://evil.example"))
        // Zero-width and format-character-split schemes must confirm (including ZWNJ/ZWJ/VS).
        assertTrue(shouldConfirmMarkdownLink("http\u200C://localhost", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https\u200C://localhost", "https://localhost"))
        assertTrue(shouldConfirmMarkdownLink("https\u200B://localhost", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("http\u200D://localhost", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https\uFE0F://localhost", "https://localhost"))
        assertTrue(shouldConfirmMarkdownLink("https://local\u200Chost", "https://evil.example"))
        // Plain-word prose and different-path labels confirm; only exact ASCII http(s) URL labels skip.
        assertTrue(shouldConfirmMarkdownLink("Click here", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("Read docs", "https://example.com/docs"))
        val familyEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        assertTrue(shouldConfirmMarkdownLink("Click $familyEmoji here", "https://example.com"))
        assertTrue(shouldConfirmMarkdownLink("https://example.com/a", "https://example.com/b"))
        assertTrue(shouldConfirmMarkdownLink("https://www.example.com/a", "https://example.com/b"))
        assertFalse(shouldConfirmMarkdownLink("https://example.com/a", "https://example.com/a"))
    }

    /** Every ASCII punctuation char adjacent to a two-label host (including `-` and `_`) still confirms. */
    @Test fun spoofPredicateConfirmsForEveryAsciiPunctuationHostBoundary() {
        val asciiPunctuation =
            (0x21..0x2F).map(Int::toChar) +
                (0x3A..0x40).map(Int::toChar) +
                (0x5B..0x60).map(Int::toChar) +
                (0x7B..0x7E).map(Int::toChar)
        asciiPunctuation.forEach { ch ->
            assertTrue(
                "leading punctuation '$ch' bypassed confirmation",
                shouldConfirmMarkdownLink("${ch}apple.com", "https://evil.example"),
            )
            assertTrue(
                "trailing punctuation '$ch' bypassed confirmation",
                shouldConfirmMarkdownLink("apple.com$ch", "https://evil.example"),
            )
        }
        assertTrue(shouldConfirmMarkdownLink("-https://localhost/admin", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("x-apple.com", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("apple.com-x", "https://apple.com"))
        assertTrue(shouldConfirmMarkdownLink("x-apple.com", "https://x-apple.com/store"))
        assertTrue(shouldConfirmMarkdownLink("Click here", "https://evil.example"))
        assertTrue(shouldConfirmMarkdownLink("https://apple.com/a", "https://apple.com/b"))
        assertFalse(shouldConfirmMarkdownLink("https://x-apple.com/store", "https://x-apple.com/store"))
    }

    private fun assertNonWhitespaceFlankedDotConfusablesConfirm() {
        val dotLikeChars = listOf('.', '\u2024', '\uFE52', '\u2027', '\u00B7', '\u22C5', '\u3002', '\uFF0E', '\uFF61')
        val nonAlnumFlanks = listOf("-", "_", "!", "$", "/", "@", "=", "\u200D", "\u00A0")
        dotLikeChars.forEach { dot ->
            val msg = "dot U+${dot.code.toString(16)}"
            if (dot != '.') {
                assertTrue(msg, shouldConfirmMarkdownLink("bank${dot}example", "https://evil.example"))
                assertTrue(msg, shouldConfirmMarkdownLink("example${dot}com", "https://example.com"))
            }
            nonAlnumFlanks.forEach { flank ->
                assertTrue("$msg left=$flank", shouldConfirmMarkdownLink("café$flank${dot}com", "https://cafe.example"))
                assertTrue(
                    "$msg right=$flank",
                    shouldConfirmMarkdownLink("café$dot${flank}com", "https://cafe.example"),
                )
                assertTrue(
                    "$msg both=$flank",
                    shouldConfirmMarkdownLink("café $flank$dot$flank", "https://cafe.example"),
                )
            }
        }
    }

    @Test fun linkConfirmationDisplayStripsUnsafeCharactersAndCapsLength() {
        assertEquals("https://trusted.example/evil.exe", markdownSafeDisplayText("https://trusted.example/\u202Eevil.exe"))
        val long = "a".repeat(MARKDOWN_LINK_CONFIRM_DISPLAY_MAX_LENGTH + 5)
        assertEquals(MARKDOWN_LINK_CONFIRM_DISPLAY_MAX_LENGTH, markdownSafeDisplayText(long).length)
    }

    /** Links that differ only after the shown text stops get distinct copy labels, so neither action collapses. */
    @Test fun copyLinkLabelsStayDistinctWhenLongLinksShareTheirShownText() {
        val shared = "https://example.com/" + "a".repeat(MARKDOWN_LINK_CONFIRM_DISPLAY_MAX_LENGTH)
        val destinations = listOf("${shared}1", "${shared}2", "${shared}3", "https://example.com/b")
        val labels = markdownCopyLinkLabels("Copy", destinations)
        val first = "Copy: ${markdownSafeDisplayText("${shared}1")}"
        assertEquals(listOf(first, "$first (2)", "$first (3)", "Copy: https://example.com/b"), labels)
    }

    @Test fun linkConfirmationAuthorityCannotBeHiddenBehindUserInfoOrUnsafeCharacters() {
        val paddedUserInfo = "https://${"accounts.google.com.".repeat(25)}@evil.example/login"
        assertFalse(isOpenableMarkdownLink(paddedUserInfo))
        assertFalse(isOpenableMarkdownLink("https://trusted.example/\u202Eevil.exe"))
        assertEquals("https://evil.example:8443", markdownLinkEffectiveAuthority("HTTPS://EVIL.EXAMPLE:8443/login"))
    }

    @Test fun httpLinksRequireAParsedHost() {
        assertFalse(isOpenableMarkdownLink("https:///missing-host"))
        assertFalse(isOpenableMarkdownLink("https:trusted.example/path"))
        assertFalse(isOpenableMarkdownLink("https://user:password@example.com/path"))
    }

    @Test fun unicodeHttpHostsAreCanonicalizedForAnnotationsAndConfirmation() {
        val unicodeUrl = "https://例え。テスト/path?q=1#section"
        val canonicalUrl = "https://xn--r8jz45g.xn--zckzah/path?q=1#section"
        val parsed = parsedOpenableMarkdownLink(unicodeUrl)
        assertEquals(canonicalUrl, parsed?.destination)
        assertEquals("https://xn--r8jz45g.xn--zckzah", parsed?.effectiveAuthority)
        assertTrue(isOpenableMarkdownLink(unicodeUrl))
        assertEquals("https://xn--r8jz45g.xn--zckzah", markdownLinkEffectiveAuthority(unicodeUrl))
        val explicit =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = unicodeUrl,
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("international domain")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        // "international domain" is a plain-word label (#5074), so it routes
        // through confirmation with the canonicalized destination.
        val explicitLink = explicit.getLinkAnnotations(0, explicit.length).single()
        assertEquals(CONFIRM_LINK_TAG_PREFIX + canonicalUrl, (explicitLink.item as LinkAnnotation.Clickable).tag)
        val autolink =
            build(
                listOf(
                    MarkdownInlineFfi.Autolink(
                        unicodeUrl,
                        MarkdownAutolinkKindFfi.URI,
                        MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        val autoLinkAnnotation = autolink.getLinkAnnotations(0, autolink.length).single()
        // A non-ASCII autolink host confirms before opening the canonical punycode destination.
        assertEquals(CONFIRM_LINK_TAG_PREFIX + canonicalUrl, (autoLinkAnnotation.item as LinkAnnotation.Clickable).tag)
    }

    @Test fun httpAuthorityCanonicalizationRejectsCredentialsAndInvalidPorts() {
        assertFalse(isOpenableMarkdownLink("https://user@例え.テスト/path"))
        assertFalse(isOpenableMarkdownLink("https://example.com:abc/path"))
        assertFalse(isOpenableMarkdownLink("https://example.com:65536/path"))
        assertFalse(isOpenableMarkdownLink("https://example.com:/path"))
        assertEquals(
            "https://[2001:db8::1]:8443/path",
            parsedOpenableMarkdownLink("HTTPS://[2001:DB8::1]:8443/path")?.destination,
        )
    }

    @Test fun nonHttpLinkRendersTextWithoutAnnotation() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "javascript:alert(1)",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("sneaky")),
                        classification = MarkdownLinkDestinationKindFfi.DANGEROUS,
                    ),
                ),
            )
        assertEquals("sneaky", annotated.text)
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
    }

    @Test fun uriAutolinkIsTappable() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Autolink(
                        "https://example.com",
                        MarkdownAutolinkKindFfi.URI,
                        MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        assertEquals("https://example.com", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("https://example.com", (link.item as LinkAnnotation.Url).url)
        assertEquals(0, link.start)
        assertEquals(19, link.end)
    }

    @Test fun paddedUriAutolinkPreservesVisibleTextButTrimsAnnotation() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Autolink(
                        "  https://example.com  ",
                        MarkdownAutolinkKindFfi.URI,
                        MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        // The author's padding stays visible, but the stored destination is
        // trimmed so the gate, the annotation, and Uri.parse agree.
        assertEquals("  https://example.com  ", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("https://example.com", (link.item as LinkAnnotation.Url).url)
    }

    @Test fun emailAutolinkOpensThroughMailto() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Autolink(
                        "user@example.com",
                        MarkdownAutolinkKindFfi.EMAIL,
                        MarkdownLinkDestinationKindFfi.CONTACT,
                    ),
                ),
            )
        // Visible text stays the bare address; the annotation carries the
        // mailto: destination ACTION_VIEW needs.
        assertEquals("user@example.com", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("mailto:user@example.com", (link.item as LinkAnnotation.Url).url)
    }

    /** A bare `www.` autolink keeps its typed text but opens `https://`, keeping ports. */
    @Test fun wwwAutolinkOpensThroughHttps() {
        listOf(
            "www.example.network/path?q=1#top" to "https://www.example.network/path?q=1#top",
            "www.example.chat" to "https://www.example.chat",
            "www.example.com:8443/x" to "https://www.example.com:8443/x",
        ).forEach { (typed, destination) ->
            val annotated = build(listOf(wwwAutolink(typed)))
            assertEquals(typed, annotated.text)
            val link = annotated.getLinkAnnotations(0, annotated.length).single()
            assertEquals(destination, (link.item as LinkAnnotation.Url).url)
            assertEquals(0, link.start)
            assertEquals(typed.length, link.end)
        }
    }

    /** A non-ASCII autolink host (homoglyph risk) opens only through the confirm dialog with its punycode host. */
    @Test fun nonAsciiHostAutolinksRouteThroughConfirmation() {
        listOf(
            wwwAutolink("www.bücher.example") to "https://www.xn--bcher-kva.example",
            httpAutolink("https://\u0430pple.com") to "https://xn--pple-43d.com",
            httpAutolink("https://\u0430pple.com/path\u0430") to "https://xn--pple-43d.com/path\u0430",
        ).forEach { (node, destination) ->
            val annotated = build(listOf(node))
            val link = annotated.getLinkAnnotations(0, annotated.length).single()
            val clickable = link.item as LinkAnnotation.Clickable
            assertEquals(CONFIRM_LINK_TAG_PREFIX + destination, clickable.tag)
            assertEquals(0, link.start)
            assertEquals(annotated.length, link.end)
        }
    }

    /** A `://` later in a scheme-less link's path or query is not mistaken for the scheme separator. */
    @Test fun nonAsciiWwwHostConfirmsWhenItsSuffixContainsAUrl() {
        listOf(
            "www.b\u00fccher.example/?next=https://example.com",
            "www.b\u00fccher.example/go/https://example.com",
        ).forEach {
            val annotated = build(listOf(wwwAutolink(it)))
            val link = annotated.getLinkAnnotations(0, annotated.length).single()
            val tag = (link.item as LinkAnnotation.Clickable).tag
            assertTrue(tag, tag.startsWith(CONFIRM_LINK_TAG_PREFIX + "https://www.xn--bcher-kva.example/"))
        }
        assertTrue(markdownAutolinkHostIsNonAscii("www.b\u00fccher.example/a://b"))
        assertFalse(markdownAutolinkHostIsNonAscii("https://example.com/?u=https://b\u00fccher.example"))
    }

    /** ASCII and punycode-typed autolinks keep the direct open, like a labeled link whose label is the host. */
    @Test fun asciiAndPunycodeAutolinksStillOpenDirectly() {
        listOf(
            "https://apple.com/\u0430" to "https://apple.com/\u0430",
            "https://example.com/path?q=1" to "https://example.com/path?q=1",
            "https://xn--pple-43d.com" to "https://xn--pple-43d.com",
        ).forEach { (typed, destination) ->
            val annotated = build(listOf(httpAutolink(typed)))
            val link = annotated.getLinkAnnotations(0, annotated.length).single()
            assertEquals(destination, (link.item as LinkAnnotation.Url).url)
        }
    }

    /** Surrounding prose and punctuation stay outside the `www.` link span MDK selected. */
    @Test fun wwwAutolinkSpanCoversOnlyTheParsedAddress() {
        val annotated =
            build(
                listOf(MarkdownInlineFfi.Text("see "), wwwAutolink("www.example.network"), MarkdownInlineFfi.Text(".")),
            )
        assertEquals("see www.example.network.", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals("https://www.example.network", (link.item as LinkAnnotation.Url).url)
        assertEquals(4, link.start)
        assertEquals(23, link.end)
    }

    /** `https://` synthesis never makes a malformed, userinfo-spoofed or non-`www.` WWW autolink tappable. */
    @Test fun wwwSynthesisCannotOpenMalformedOrNonWwwText() {
        listOf(
            "javascript:alert(1)",
            "www.exa mple.com",
            "example.network",
            "www.example.com@evil.example",
        ).forEach { typed ->
            val annotated = build(listOf(wwwAutolink(typed)))
            assertEquals(typed, annotated.text)
            assertTrue(typed, annotated.getLinkAnnotations(0, annotated.length).isEmpty())
        }
    }

    /** Destination synthesis is per kind: URI passes through trimmed, email gains mailto:, www gains https://. */
    @Test fun autolinkDestinationIsSynthesizedOnlyForItsKind() {
        val uri = MarkdownAutolinkKindFfi.URI
        val email = MarkdownAutolinkKindFfi.EMAIL
        val www = MarkdownAutolinkKindFfi.WWW
        assertEquals("https://example.com", markdownAutolinkDestination(" https://example.com ", uri))
        assertEquals("www.example.com", markdownAutolinkDestination("www.example.com", uri))
        assertEquals("mailto:a@example.com", markdownAutolinkDestination("a@example.com", email))
        assertEquals("https://WWW.example.com", markdownAutolinkDestination(" WWW.example.com ", www))
        assertEquals("example.com", markdownAutolinkDestination("example.com", www))
    }

    private fun httpAutolink(typed: String) =
        MarkdownInlineFfi.Autolink(
            typed,
            MarkdownAutolinkKindFfi.URI,
            MarkdownLinkDestinationKindFfi.WEB,
        )

    /** Builds the AST node MDK emits for a scheme-less `www.` address. */
    private fun wwwAutolink(typed: String) =
        MarkdownInlineFfi.Autolink(
            typed,
            MarkdownAutolinkKindFfi.WWW,
            MarkdownLinkDestinationKindFfi.WEB,
        )

    /** Only http, https and mailto open, case-insensitively — every other scheme stays inert. */
    @Test fun schemeAllowlistAdmitsExactlyTheExternalSchemes() {
        // Allowed, case-insensitively.
        assertTrue(isOpenableMarkdownLink("https://example.com"))
        assertTrue(isOpenableMarkdownLink("HTTP://EXAMPLE.COM"))
        assertTrue(isOpenableMarkdownLink("mailto:user@example.com"))
        assertTrue(isOpenableMarkdownLink("MAILTO:USER@EXAMPLE.COM"))
        // tel: and custom app schemes are not openable.
        assertFalse(isOpenableMarkdownLink("tel:+15551234567"))
        assertFalse(isOpenableMarkdownLink("whitenoise://invite/abc"))
        assertFalse(isOpenableMarkdownLink("whitenoise-staging://invite/abc"))
        assertFalse(isOpenableMarkdownLink("  tel:+15551234567  "))
        // Denied: script/data/file/ftp and anything unknown stays inert.
        assertFalse(isOpenableMarkdownLink("javascript:alert(1)"))
        assertFalse(isOpenableMarkdownLink("data:text/html;base64,PGI+"))
        assertFalse(isOpenableMarkdownLink("file:///etc/passwd"))
        assertFalse(isOpenableMarkdownLink("ftp://example.com/file"))
        assertFalse(isOpenableMarkdownLink("nostr:npub1abc"))
        assertFalse(isOpenableMarkdownLink("httpsx://example.com"))
        assertFalse(isOpenableMarkdownLink("intent://scan/#Intent;end"))
        assertFalse(isOpenableMarkdownLink("no-scheme-at-all"))
        assertFalse(isOpenableMarkdownLink(":missing-scheme"))
        assertFalse(isOpenableMarkdownLink(""))
    }

    @Test fun schemeAllowlistIsLocaleIndependent() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue(isOpenableMarkdownLink("HTTPS://example.com"))
            assertTrue(isOpenableMarkdownLink("MAILTO:user@example.com"))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test fun mailtoLinkCarriesAnnotationButTelStaysInert() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "mailto:user@example.com",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("mail")),
                        classification = MarkdownLinkDestinationKindFfi.CONTACT,
                    ),
                    MarkdownInlineFfi.Text(" "),
                    MarkdownInlineFfi.Link(
                        dest = "tel:+15551234567",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("call")),
                        classification = MarkdownLinkDestinationKindFfi.CONTACT,
                    ),
                ),
            )
        assertEquals("mail call", annotated.text)
        val links = annotated.getLinkAnnotations(0, annotated.length)
        // tel: is inert, so only mailto carries an annotation — and it routes
        // through the confirm-on-open path like any explicit link (#273).
        assertEquals(1, links.size)
        assertEquals(CONFIRM_LINK_TAG_PREFIX + "mailto:user@example.com", (links[0].item as LinkAnnotation.Clickable).tag)
    }

    @Test fun whitespacePaddedUrlsAreNormalizedNotRejected() {
        // The gate accepts a padded http(s) URL…
        assertTrue(isOpenableMarkdownLink("  https://example.com"))
        // …but padding never launders a forbidden scheme through.
        assertFalse(isOpenableMarkdownLink(" javascript:alert(1)"))
        // The annotation must carry the TRIMMED destination: Uri.parse of a
        // padded string yields a null scheme, so storing the raw form would
        // pass the gate and then fail at launch.
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "  https://example.com  ",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("padded")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        assertEquals("padded", annotated.text)
        // "padded" is a plain-word label (#5074), so it routes through
        // confirmation with the TRIMMED destination.
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(CONFIRM_LINK_TAG_PREFIX + "https://example.com", (link.item as LinkAnnotation.Clickable).tag)
        // A padded javascript: destination stays completely inert.
        val inert =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = " javascript:alert(1)",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("sneaky")),
                        classification = MarkdownLinkDestinationKindFfi.DANGEROUS,
                    ),
                ),
            )
        assertTrue(inert.getLinkAnnotations(0, inert.length).isEmpty())
    }

    @Test fun shortenedBech32KeepsTwelvePlusSixAroundAnEllipsis() {
        val npub = "npub1" + "q".repeat(58)
        assertEquals("npub1qqqqqqq…qqqqqq", shortenedBech32(npub))
        // At or under the shortened length there is nothing to save — pass through.
        assertEquals("npub1qqqqqqqqqqqqqq", shortenedBech32("npub1qqqqqqqqqqqqqq"))
        assertEquals("note1abc", shortenedBech32("note1abc"))
        // One char over the pass-through budget shortens.
        assertEquals("npub1qqqqqqq…qqqqqq", shortenedBech32("npub1" + "q".repeat(15)))
    }

    @Test fun plaintextResolverHandlesNprofileNostrMentionsWithoutAtSigil() {
        val nprofile = "nprofile1" + "q".repeat(70)
        val resolved =
            resolveMentionsInPlaintext(
                "hello nostr:$nprofile!",
                resolver = { bech32 -> "Bob".takeIf { bech32 == nprofile } },
            )
        assertEquals("hello @Bob!", resolved)
    }

    @Test fun plaintextResolverFallsBackToShortenedNprofile() {
        val nprofile = "nprofile1" + "z".repeat(70)
        val resolved = resolveMentionsInPlaintext("hello nostr:$nprofile,", resolver = { null })
        assertEquals("hello @nprofile1zzz…zzzzzz,", resolved)
    }

    @Test fun plaintextResolverIgnoresNpubRelayHintSuffixesWithoutEatingFollowingWords() {
        val npub = "npub1" + "q".repeat(58)
        val resolved =
            resolveMentionsInPlaintext(
                "hello nostr:$npub?relay=wss://relay.example after",
                resolver = { bech32 -> "Alice".takeIf { bech32 == npub } },
            )
        assertEquals("hello @Alice after", resolved)
    }

    @Test fun plaintextResolverPreservesPunctuationAfterNpubRelayHintSuffixes() {
        val npub = "npub1" + "q".repeat(58)
        val resolved =
            resolveMentionsInPlaintext(
                "hello nostr:$npub?relay=wss://relay.example! next " +
                    "nostr:$npub?relay=wss://relay.example, ok",
                resolver = { bech32 -> "Alice".takeIf { bech32 == npub } },
            )
        assertEquals("hello @Alice! next @Alice, ok", resolved)
    }

    @Test fun plaintextResolverStripsUnsafeUnicodeAroundMentions() {
        val npub = "npub1" + "q".repeat(58)
        val resolved =
            resolveMentionsInPlaintext(
                "pay\u202E $100 nostr:$npub\u200B now",
                resolver = { bech32 -> "Alice".takeIf { bech32 == npub } },
            )
        assertEquals("pay $100 @Alice now", resolved)
    }

    @Test fun unresolvedMentionRendersShortenedBech32InCodeStyleWithProfileAnnotation() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            build(listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))))
        assertEquals("@npub1qqqqqqq…qqqqqq", annotated.text)
        val code = annotated.spanStyles.single()
        assertEquals(FontFamily.Monospace, code.item.fontFamily)
        assertEquals(0, code.start)
        assertEquals(annotated.length, code.end)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        val clickable = link.item as LinkAnnotation.Clickable
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + npub, clickable.tag)
        // The annotation must carry its own styles: a styles-less link is
        // painted in the theme's default link color, which vanishes on the
        // outgoing (primary-container) bubble.
        assertEquals(FontFamily.Monospace, clickable.styles?.style?.fontFamily)
    }

    @Test fun resolvedMentionRendersBoldDisplayName() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { bech32 -> "Alice".takeIf { bech32 == npub } },
            )
        assertEquals("@Alice", annotated.text)
        val bold = annotated.spanStyles.single()
        assertEquals(FontWeight.Bold, bold.item.fontWeight)
        assertEquals(0, bold.start)
        assertEquals(6, bold.end)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        val clickable = link.item as LinkAnnotation.Clickable
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + npub, clickable.tag)
        // Explicit annotation styles (see the unresolved-mention test): the
        // bold run must also ride the link itself so it inherits the visible
        // color, not the theme's default link color.
        assertEquals(FontWeight.Bold, clickable.styles?.style?.fontWeight)
    }

    @Test fun resolvedGroupMemberMentionKeepsTheAtPrefixAndMentionStyling() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { "Alice" },
            )
        // A current member is addressed: the "@" mention treatment stays.
        assertEquals("@Alice", annotated.text)
        val bold = annotated.spanStyles.single()
        assertEquals(FontWeight.Bold, bold.item.fontWeight)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + npub, (link.item as LinkAnnotation.Clickable).tag)
    }

    @Test fun customBubbleMentionOmitsDecorativeBackground() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = SpanStyle(color = Color.Black),
                mentionDisplayName = { "Alice" },
                useDecorativeBackgrounds = false,
            )
        assertEquals(
            Color.Unspecified,
            annotated.spanStyles
                .single()
                .item.background,
        )
    }

    /** An external identity has the member username styling while navigation retains its canonical public key. */
    @Test fun resolvedExternalReferenceSharesMentionAppearanceAndStaysTappable() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { "Alice" },
                // Resolves to a name, but the account is NOT in the active group.
            )
        // #2689 supersedes the old roster-dependent visual treatment; identity and navigation stay intact.
        assertEquals("@Alice", annotated.text)
        assertEquals(
            FontWeight.Bold,
            annotated
                .spanStyles
                .single()
                .item
                .fontWeight,
        )
        // Still tappable through to the in-app profile sheet (#259 preserved).
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + npub, (link.item as LinkAnnotation.Clickable).tag)
    }

    /** An uncached external identity keeps a bounded clickable fallback without consulting roster authority. */
    @Test fun unresolvedExternalReferenceSharesMentionAppearanceAndStaysTappable() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { null },
            )
        // Unknown external profiles have the same bounded identity fallback as members.
        assertEquals("@npub1qqqqqqq…qqqqqq", annotated.text)
        val code = annotated.spanStyles.single()
        assertEquals(FontFamily.Monospace, code.item.fontFamily)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + npub, (link.item as LinkAnnotation.Clickable).tag)
    }

    /** Relay-hinted profile encodings use the same resolved username presentation as npub references. */
    @Test fun externalNprofileReferenceUsesTheSameUsernameAppearance() {
        val nprofile = "nprofile1" + "q".repeat(60)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(
                        MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, nprofile)),
                    ),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { "Bob" },
            )
        // Encoding and roster membership do not change the visible username contract.
        assertEquals("@Bob", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + nprofile, (link.item as LinkAnnotation.Clickable).tag)
    }

    @Test fun resolvedMentionWithoutAMembershipResolverKeepsTheAtPrefix() {
        val npub = "npub1" + "q".repeat(58)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, npub))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { "Alice" },
                // Profile identity is independent of roster availability:
                // behavior so roster-less callers are unchanged.
            )
        assertEquals("@Alice", annotated.text)
    }

    /** A parsed NIP-21 profile URI displays its name while retaining the original in-app profile target. */
    @Test fun profileUriResolvesTheSameUsernameAndKeepsTheCanonicalTarget() {
        val nprofile = "nprofile1" + "q".repeat(60)
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines =
                    listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPROFILE, nprofile))),
                codeStyle = codeStyle,
                linkStyle = linkStyle,
                mentionDisplayName = { "Alice" },
            )
        assertEquals("@Alice", annotated.text)
        assertEquals(
            FontWeight.Bold,
            annotated
                .spanStyles
                .single()
                .item
                .fontWeight,
        )
        // The username label keeps the original nprofile target and explicit visible link style.
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        val clickable = link.item as LinkAnnotation.Clickable
        assertEquals(NOSTR_PROFILE_LINK_TAG_PREFIX + nprofile, clickable.tag)
        assertEquals(FontWeight.Bold, clickable.styles?.style?.fontWeight)
    }

    @Test fun nonProfileNostrEntitiesAreStyledButInert() {
        val note = "note1" + "q".repeat(58)
        val nevent = "nevent1" + "q".repeat(60)
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, note)),
                    MarkdownInlineFfi.Text(" "),
                    MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NEVENT, nevent)),
                ),
            )
        assertEquals("@note1qqqqqqq…qqqqqq nevent1qqqqq…qqqqqq", annotated.text)
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
        // Both entities still get the monospace treatment.
        assertEquals(2, annotated.spanStyles.count { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test fun headingRampMapsSixDistinctTiersAllSemiBold() {
        val typography = Typography()
        val expectedSizes =
            mapOf(
                1 to typography.headlineSmall.fontSize,
                2 to typography.titleLarge.fontSize,
                3 to 20.sp,
                4 to 18.sp,
                5 to typography.bodyLarge.fontSize,
                6 to typography.bodyMedium.fontSize,
            )
        expectedSizes.forEach { (level, size) ->
            val style = markdownHeadingTextStyle(level, typography)
            assertEquals("level $level", size, style.fontSize)
            assertEquals("level $level", FontWeight.SemiBold, style.fontWeight)
        }
        // Six distinct, strictly descending sizes — every tier reads
        // differently in a bubble.
        val sizes = (1..6).map { markdownHeadingTextStyle(it, typography).fontSize.value }
        assertEquals(6, sizes.distinct().size)
        assertEquals(sizes.sortedDescending(), sizes)
        // Out-of-range levels clamp to the smallest tier.
        assertEquals(typography.bodyMedium.fontSize, markdownHeadingTextStyle(7, typography).fontSize)
    }

    @Test fun listMarkersFormatBulletAndOrderedKinds() {
        val bullet = MarkdownListKindFfi.Bullet(marker = "-")
        assertEquals("•", markdownListMarker(bullet, index = 0))
        assertEquals("•", markdownListMarker(bullet, index = 4))
        val ordered = MarkdownListKindFfi.Ordered(start = 3u, delimiter = ".")
        assertEquals("3.", markdownListMarker(ordered, index = 0))
        assertEquals("5.", markdownListMarker(ordered, index = 2))
        // start is FFI-supplied: UInt.MAX_VALUE must not wrap to a small
        // number — the marker math runs in Long.
        val huge = MarkdownListKindFfi.Ordered(start = UInt.MAX_VALUE, delimiter = ".")
        assertEquals("4294967295.", markdownListMarker(huge, index = 0))
        assertEquals("4294967296.", markdownListMarker(huge, index = 1))
    }

    @Test fun chatLinkAutolinkOpensInAppWithItsSentText() {
        val annotated = build(listOf(appAutolink("marmot://chat/00112233AABBCCDD")))
        assertEquals("marmot://chat/00112233AABBCCDD", annotated.text)
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(
            APP_LINK_TAG_PREFIX + "marmot://chat/00112233aabbccdd",
            (link.item as LinkAnnotation.Clickable).tag,
        )
    }

    @Test fun chatLinkToAKnownChatShowsTheChatName() {
        val inlines = listOf(appAutolink("marmot://chat/00112233aabbccdd"))
        val annotated =
            markdownInlinesToAnnotatedString(
                inlines,
                codeStyle,
                linkStyle,
                chatLinkTitle = { id -> "Book club".takeIf { id == "00112233aabbccdd" } },
            )
        assertEquals(setOf("00112233aabbccdd"), markdownInlineChatLinkGroupIds(inlines))
        assertEquals("Book club", annotated.text)
        assertTrue(annotated.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(
            APP_LINK_TAG_PREFIX + "marmot://chat/00112233aabbccdd",
            (link.item as LinkAnnotation.Clickable).tag,
        )
    }

    @Test fun chatLinkToAnUnknownChatKeepsTheSentText() {
        val annotated =
            markdownInlinesToAnnotatedString(
                listOf(appAutolink("marmot://chat/00112233aabbccdd")),
                codeStyle,
                linkStyle,
                chatLinkTitle = { null },
            )
        assertEquals("marmot://chat/00112233aabbccdd", annotated.text)
    }

    @Test fun malformedChatLinkStaysInert() {
        val annotated = build(listOf(appAutolink("marmot://chat/not-hex")))
        assertEquals("marmot://chat/not-hex", annotated.text)
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
    }

    @Test fun labelledChatLinkOpensInAppWithoutConfirmation() {
        val annotated =
            build(
                listOf(
                    MarkdownInlineFfi.Link(
                        dest = "whitenoise://chat/00112233aabbccdd",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("https://example.com")),
                        classification = MarkdownLinkDestinationKindFfi.APP,
                    ),
                ),
            )
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(
            APP_LINK_TAG_PREFIX + "marmot://chat/00112233aabbccdd",
            (link.item as LinkAnnotation.Clickable).tag,
        )
    }

    @Test fun profileLinkAutolinkOpensInApp() {
        val npub = "npub1" + "a".repeat(58)
        val annotated = build(listOf(appAutolink("marmot://profile/$npub")))
        val link = annotated.getLinkAnnotations(0, annotated.length).single()
        assertEquals(APP_LINK_TAG_PREFIX + "marmot://profile/$npub", (link.item as LinkAnnotation.Clickable).tag)
    }

    @Test fun inAppLinksCoverOnlyChatAndProfileRoutes() {
        assertEquals("marmot://chat/0a", inAppMarkdownLink(" whitenoise://chat/0A "))
        assertEquals(null, inAppMarkdownLink("https://example.com/chat/0a"))
        assertEquals(null, inAppMarkdownLink("marmot://settings"))
        assertEquals(null, inAppMarkdownLink("marmot://chat/0a/extra"))
    }

    private fun appAutolink(url: String): MarkdownInlineFfi.Autolink {
        val kind = MarkdownLinkDestinationKindFfi.APP
        return MarkdownInlineFfi.Autolink(url, MarkdownAutolinkKindFfi.URI, kind)
    }
}
