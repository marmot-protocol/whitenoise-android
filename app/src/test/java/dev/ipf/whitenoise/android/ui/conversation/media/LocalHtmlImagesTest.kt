package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which pictures a page may name, and what stands in for the ones it may not show. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalHtmlImagesTest {
    private val labels = HtmlPictureLabels("Download", "Retry")

    /** The page rebuilt from [html]. */
    private suspend fun page(
        html: String,
        lifted: Int = 0,
    ) = LocalHtmlPolicy.sanitize(html, ORIGIN, lifted)

    /** The addresses of all pictures in the page. */
    private fun LocalHtmlDocument.sources() = Jsoup.parse(html).select("img").map { it.attr("src") }

    /** A picture used in a style, drawing or comment is never decoded or served. */
    @Test fun onlyPicturesOfKeptImagesAreEverNamed() =
        runTest {
            val doc =
                page(
                    "<style>p{background:url($ORIGIN/0)}</style><p style='background:url($ORIGIN/1)'>x</p>" +
                        "<svg><image href='$ORIGIN/2'/><rect fill='url($ORIGIN/3)'/></svg><!-- $ORIGIN/4 -->" +
                        "<script>$ORIGIN/5</script><img src='$ORIGIN/6'><img src='$ORIGIN/6'>" +
                        "<a href='$ORIGIN/7'>link</a><img srcset='$ORIGIN/8 2x'>",
                    lifted = 9,
                )
            assertEquals(setOf("6"), doc.embedded)
            assertTrue(doc.linked.isEmpty())
            assertTrue("no link may name a picture address", doc.links.isEmpty())
            assertTrue(doc.omitted)
        }

    /** The same address is one picture, and its website is known before the tap. */
    @Test fun linkedPicturesNameTheirWebsiteOnce() =
        runTest {
            val doc =
                page(
                    "<img src='https://A.example/x.png#top'><img src='https://a.example/x.png'>" +
                        "<img src='https://b.example:443/y'>",
                )
            assertEquals(listOf("a.example", "b.example"), doc.linked.map { it.website })
            assertEquals(listOf("$ORIGIN/w0", "$ORIGIN/w0", "$ORIGIN/w1"), doc.sources())
            assertFalse("the page must not hold a website address", "a.example" in doc.html)
            assertFalse("nothing was left out yet", doc.omitted)
        }

    /** Only plain https addresses of named websites are offered. */
    @Test fun unsafeAddressesAreRefused() =
        runTest {
            for (source in listOf(
                "http://a.example/x",
                "//a.example/x",
                "relative.png",
                "https://localhost/x",
                "https://192.168.1.4/x",
                "https://[::1]/x",
                "https://router/x",
                "https://com./x",
                "https://a.example./x",
                "https://a.example:8443/x",
                "https://user:secret@a.example/x",
                "file:///etc/hosts",
                "content://media/1",
                "javascript:alert(1)",
                "data:image/png;base64,AAAA",
                "$ORIGIN/0",
                "$ORIGIN/00",
                "$ORIGIN/-1",
                "$ORIGIN/w0",
                "https://a.example/" + "x".repeat(3000),
            )) {
                val doc = page("<img src='$source' alt=Garden>")
                assertTrue(source, doc.embedded.isEmpty() && doc.linked.isEmpty())
                assertTrue(source, doc.omitted)
                assertEquals(source, listOf(""), doc.sources())
                val box = Jsoup.parse(doc.withPictures(emptyMap(), emptySet(), emptySet(), labels).html).body()
                assertEquals(source, "Garden", box.text())
                assertTrue(source, box.select("a").isEmpty())
            }
        }

    /** Embedded and linked pictures share one count. */
    @Test fun aPageNamesAtMostSixtyFourPictures() =
        runTest {
            val embedded = (0 until 40).joinToString("") { "<img src='$ORIGIN/$it'>" }
            val linked = (0 until 40).joinToString("") { "<img src='https://a.example/$it'>" }
            val doc = page(embedded + linked, lifted = 40)
            assertEquals(40, doc.embedded.size)
            assertEquals(24, doc.linked.size)
            assertTrue(doc.omitted)
        }

    /** Only the description and sane sizes are kept. */
    @Test fun imageAttributesAreValidatedAndHintsAreIgnored() =
        runTest {
            val doc =
                page(
                    "<picture><source srcset='https://b.example/y 2x'><img src='https://a.example/x' alt='A garden' " +
                        "width=50% height=20 srcset='https://b.example/z 2x' sizes=1px loading=lazy></picture>",
                )
            val image = Jsoup.parse(doc.html).select("img").single()
            assertEquals(setOf("src", "alt", "width", "height"), image.attributes().map { it.key }.toSet())
            assertFalse(doc.omitted)
            assertEquals(1, doc.linked.size)
            val odd = page("<img src='https://a.example/x' width='90px;' onerror=x usemap='#a'>")
            assertFalse(
                Jsoup
                    .parse(odd.html)
                    .select("img")
                    .single()
                    .hasAttr("width"),
            )
            assertTrue(odd.omitted)
        }

    /** The browser gets a picture only under an address this app answers. A website picture becomes the button. */
    @Test fun missingPicturesBecomeButtonsOrTheirDescription() =
        runTest {
            val doc =
                page(
                    "<p><img src='$ORIGIN/0' alt='Roses'><img src='$ORIGIN/1' alt='&lt;b>Tulips'>" +
                        "<img src='https://a.example/x' alt='Lilies'><img src='https://a.example/y'>" +
                        "<img src='https://a.example/z' alt=''></p>",
                    lifted = 2,
                )
            val picture = checkNotNull(ReencodedPicture.of(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888), 10_000))
            val shown = doc.withPictures(mapOf("0" to picture), setOf("w0", "w1"), setOf("w1"), labels)
            val body = Jsoup.parse(shown.html).body()
            assertEquals(listOf("$ORIGIN/0"), body.select("img").map { it.attr("src") })
            assertEquals("only the sender's words stand for it", "<b>Tulips", body.selectFirst("p")!!.ownText())
            val buttons = body.select(".wn-picture")
            assertEquals(listOf("Download, Lilies", "Retry"), buttons.map { it.attr("aria-label") })
            assertEquals(listOf("Lilies", ""), buttons.map { it.text() })
            assertEquals(listOf("w0", "w1").map { HTML_PICTURES_LINK + it }, buttons.map { it.attr("href") })
            assertEquals(setOf("$ORIGIN/0"), shown.pictures.keys)
        }

    /** A button holds the space of its picture only when both edges are known and it fits inside them. */
    @Test fun aButtonReservesTheSizeTheSenderGave() =
        runTest {
            val sizes = listOf("width=600 height=300", "width=600", "width=100% height=300", "width=40 height=40")
            val doc = page(sizes.withIndex().joinToString("") { (i, size) -> "<img src='https://a.example/$i' $size>" })
            val waiting = doc.linked.map { it.name }.toSet()
            val body = Jsoup.parse(doc.withPictures(emptyMap(), waiting, emptySet(), labels).html).body()
            val styles = body.select(".wn-picture").map { it.attr("style") }
            assertTrue(styles.first(), styles.first().startsWith("width:600px;aspect-ratio:600/300;"))
            assertEquals(listOf("", "", ""), styles.drop(1))
        }

    /** Chat cannot offer a download, so its still keeps a button's place and words, and hides the rest of it. */
    @Test fun aPageForChatHidesItsButtons() =
        runTest {
            val doc = page("<img src='https://a.example/x' alt=Roses width=600 height=300><svg><path d='M0,0'/></svg>")
            val body = Jsoup.parse(doc.withPictures(emptyMap(), setOf("w0"), emptySet(), labels).withoutButtons().html)
            val button = body.selectFirst("a")!!
            assertEquals("Roses", button.text())
            assertTrue(button.attr("style"), button.attr("style").startsWith("width:600px;aspect-ratio:600/300;"))
            assertTrue(button.attr("style"), button.attr("style").endsWith(";border-color:transparent"))
            val drawings = body.select("svg").map { it.attr("style") }
            assertEquals("only the button's", listOf("visibility:hidden", ""), drawings)
        }

    /** Links cannot nest, so the button stands in front and the sender's link keeps its place and words. */
    @Test fun aWaitingPictureInsideALinkLeavesTheLinkUsable() =
        runTest {
            val doc = page("<a href='https://b.example/'>See<img src='https://a.example/x' alt=Roses>now</a>")
            val body = Jsoup.parse(doc.withPictures(emptyMap(), setOf("w0"), emptySet(), labels).html).body()
            val (button, link) = body.select("a")
            assertEquals("Download, Roses", button.attr("aria-label"))
            assertEquals("See Roses now", link.text())
            assertEquals("https://b.example/", doc.destination(link.attr("href")))
        }

    /** No sender can write the button's address, and only its exact address opens the download. */
    @Test fun onlyThisAppMakesDownloadButtons() =
        runTest {
            val button = "${HTML_PICTURES_LINK}w0"
            val links = "<a href='$button'>x</a><a href='${button.uppercase()}'>y</a>"
            val doc = page("$links<img src='https://a.example/x'>")
            assertFalse(HTML_PICTURES_LINK in doc.html.lowercase())
            assertEquals(button, doc.destination(button))
            val unknown = listOf("$button/", "${HTML_PICTURES_LINK}w1", HTML_PICTURES_LINK)
            for (other in unknown + listOf("wn-document-link:0", "wn-document-link:")) {
                assertNull(other, doc.destination(other))
            }
        }

    /** A picture too small to see is there to report the reader, so it is neither shown nor offered. */
    @Test fun trackingPixelsAreDropped() =
        runTest {
            val exact = listOf("width=1 height=1", "width=0", "height=' 1 '")
            for (size in exact + listOf("width=01", "height=1px", "width=1.5", "height=0%")) {
                val doc = page("<p>x</p><img src='https://a.example/t' $size>")
                assertTrue(size, doc.linked.isEmpty() && doc.sources().isEmpty())
            }
            for (size in listOf("width=1%", "width=2", "width=10", "height=auto", "height=''")) {
                assertEquals(size, 1, page("<img src='https://a.example/t' $size>").linked.size)
            }
            assertEquals(1, page("<img src='$ORIGIN/0' width=1>", lifted = 1).embedded.size)
        }

    /** The content policy names one origin and never data addresses. */
    @Test fun thePolicyAllowsPicturesOnlyFromThisOpening() =
        runTest {
            val policy =
                Jsoup
                    .parse(page("<p>x</p>").html)
                    .selectFirst("meta[http-equiv=Content-Security-Policy]")!!
                    .attr("content")
            assertEquals(
                "default-src 'none'; img-src $ORIGIN; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'",
                policy,
            )
            assertFalse("a data address in the sender's CSS must stay undecoded", "data:" in policy)
        }

    /** Pictures that are missing from the page count as left out, unused copies of them do not. */
    @Test fun onlyPicturesMissingFromThePageAreReported() =
        runTest {
            for (unseen in listOf(
                "<img src='$ORIGIN/0' srcset='$ORIGIN/1 2x'>",
                "<link rel='shortcut icon' href='$ORIGIN/1'><img src='$ORIGIN/0'>",
                "<!-- $ORIGIN/1 --><img src='$ORIGIN/0'>",
            )) {
                assertFalse(unseen, page(unseen, lifted = 2).omitted)
            }
            for (missing in listOf(
                "<style>p{background:url($ORIGIN/0)}</style><p>x</p>",
                "<p style='background:url($ORIGIN/0)'>x</p>",
                "<svg><image href='$ORIGIN/0' /></svg>",
                "<img src='$ORIGIN/7'>",
            )) {
                assertTrue(missing, page(missing, lifted = 1).omitted)
            }
        }

    /** A name that only ends alike is another website. */
    @Test fun websitesAreMatchedByWholeNames() {
        val named = setOf("a.example")
        for ((host, allowed) in mapOf(
            "a.example" to true,
            "cdn.A.example" to true,
            "ba.example" to false,
            "a.example.evil.example" to false,
            "example" to false,
        )) {
            assertEquals(host, allowed, isNamedWebsite(java.net.URL("https://$host/x"), named))
        }
        assertNull(fetchableHtmlPicture("https://a.example\\@evil.example/x")?.takeIf { it.second == "a.example" })
    }

    private companion object {
        const val ORIGIN = "https://0123456789abcdef0123456789abcdef.invalid"
    }
}
