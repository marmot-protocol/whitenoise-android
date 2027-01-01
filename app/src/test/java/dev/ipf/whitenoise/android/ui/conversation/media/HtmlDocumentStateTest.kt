package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Base64
import java.util.concurrent.TimeUnit

/** One opened page: which pictures it shows, when it asks a website for one, and when it stops asking. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlDocumentStateTest {
    private val picture = testPicture()
    private val embedded = "data:image/png;base64," + Base64.getEncoder().encodeToString(picture)
    private val requested = mutableListOf<String>()
    private val allowed = AllowedPictureWebsites()
    private var current = true

    /** Puts the shared test decoder back. */
    @After fun restoreDecoder() = IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)

    /** A reader state that records every requested address and answers it with [fetch]. */
    private fun state(
        nanoTime: () -> Long = System::nanoTime,
        account: String = "account",
        fetch: HtmlPictureFetch = { picture },
    ) = HtmlDocumentState(
        account = account,
        file = "file",
        labels = HtmlPictureLabels("Download", "Retry"),
        isCurrent = { current },
        sourcePicture = { "[picture $it]" },
        allowed = allowed,
        fetch = { request ->
            requested += request.url
            fetch(request)?.also { request.transferred = it.size }
        },
        nanoTime = nanoTime,
    )

    /** Opens [html] as a file held in memory. */
    private suspend fun HtmlDocumentState.open(html: String) {
        open(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray())))
    }

    /** Answers yes for every website of the page and downloads. */
    private suspend fun HtmlDocumentState.allowAndDownload() {
        allowWebsites()
        download()
    }

    /** The number of pictures the page can show. */
    private fun HtmlDocumentState.shown() = checkNotNull(page).pictures.size

    /** [count] pictures of one website. */
    private fun linked(count: Int) = (0 until count).joinToString("") { "<img src='https://a.example/$it'>" }

    /** A page that only its scripts would fill opens as an error, not as an empty screen. Source stays readable. */
    @Test fun aPageThatShowsNothingIsAnError() =
        runTest {
            val state = state()
            state.open("<div id=root></div><script>render()</script>")
            assertEquals(HtmlReaderError.Unavailable, state.error)
            assertTrue("render()" in checkNotNull(state.source))
            for (html in listOf("", "<p>x</p><script>render()</script>", linked(1) + "<script>render()</script>")) {
                state.reset()
                state.open(html)
                assertNull(html, state.error)
            }
        }

    /** A chart drawn with styles alone is something to see, however its bars are styled. */
    @Test fun aChartWithoutTextIsShown() =
        runTest {
            val state = state()
            val script = "<script>animate()</script>"
            val charts =
                listOf(
                    "<div style='height:9px;background:red'></div>",
                    "<style>.bar{height:9px;background:red}</style><div class=bar></div>",
                    "<style>@media screen{#bar::after{content:'x'}}</style><div id=bar></div>",
                    "<style>section > i{border-top:9px solid red}</style><section><i></i></section>",
                    "<style>:first-child{background:red}</style><div></div>",
                    "<style>.bar{i{color:red}background:red}</style><div class=bar></div>",
                    "<style>body::before{content:'';height:9px;background:red}</style>",
                    "<style>:root{background:linear-gradient(red,blue)}</style>",
                    "<style>@keyframes a{from{width:0}to{background:red}}i{animation:a 1s}</style><i></i>",
                    "<hr>",
                )
            for (html in charts) {
                state.reset()
                state.open(html + script)
                assertNull(html, state.error)
            }
            state.open("<style>body{background:red}.app{border:0;margin:0}</style><div id=root class=app></div>$script")
            assertEquals(HtmlReaderError.Unavailable, state.error)
        }

    /** Opening a file shows its own pictures and makes no request for the others. */
    @Test fun openingShowsEmbeddedPicturesAndRequestsNothing() =
        runTest {
            val state = state()
            state.open(
                "<p style='background:url(https://b.example/c)'>x</p><img src='$embedded'>" +
                    "<img src='https://a.example/1' srcset='https://a.example/2 2x'>" +
                    "<video poster='https://a.example/3'>",
            )
            assertEquals(1, state.shown())
            assertEquals(listOf("a.example"), state.waiting.map { it.website })
            assertTrue("nothing may be requested before the tap", requested.isEmpty())
            assertNull(state.error)
        }

    /**
     * Base64 picture data leaves the page wherever an address can stand, and only this app's own encoding is delivered.
     * Data written in another way or place stays as text that the page's policy never lets a browser decode.
     */
    @Test fun base64PictureDataNeverReachesThePage() =
        runTest {
            val state = state()
            val payload = embedded.substringAfter("base64,")
            state.open(
                "<style>p{background:url($embedded)}</style><p style='background:url($embedded)'>x</p>" +
                    "<svg><image href='$embedded'/></svg><!--<img src='$embedded'>--><img src='$embedded'>",
            )
            val page = checkNotNull(state.page)
            assertFalse(payload in page.html)
            assertEquals("only the <img> gets a picture", 1, page.pictures.size)
            assertNotEquals(
                picture.toList(),
                page.pictures.values
                    .single()
                    .bytes
                    .toList(),
            )
            assertTrue(page.omitted)
            assertFalse("Source shows a note in place of the data", payload in checkNotNull(state.source))
            assertTrue("[picture ${picture.size}]" in checkNotNull(state.source))
        }

    /** A sentence about picture addresses reads the same in both views, next to a picture that is one. */
    @Test fun wordsAboutPictureAddressesStayReadable() =
        runTest {
            val words = "Use \"data:image/png;base64, then append the encoded bytes\" to embed."
            val state = state()
            state.open("<p>$words</p><img src='$embedded' alt='$words'>")
            val page = checkNotNull(state.page)
            assertEquals(1, page.pictures.size)
            val shown = Jsoup.parse(page.html)
            assertEquals(words, shown.selectFirst("p")?.text())
            assertEquals(words, shown.selectFirst("img")?.attr("alt"))
            assertEquals("<p>$words</p><img src='[picture ${picture.size}]' alt='$words'>", state.source)
        }

    /** A wrong character near the start does not turn the rest of a large picture into text. */
    @Test fun aLargePictureWithAWrongCharacterLeavesItsDescription() =
        runTest {
            val state = state()
            val rest = "A".repeat(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1)
            state.open("<h1>Notes</h1><img alt=damaged src=\"data:image/png;base64,AA!$rest\"><img src='$embedded'>")
            assertNull(state.error)
            assertEquals(1, state.shown())
            assertEquals("Notes damaged", Jsoup.parse(checkNotNull(state.page).html).body().text())
        }

    /** Damaged and unsupported pictures cost only themselves. */
    @Test fun badPicturesLeaveTheirDescriptionsAndThePageStillOpens() =
        runTest {
            val state = state()
            state.open(
                "<h1>Notes</h1><img alt=damaged src='data:image/png;base64,AAAA'>" +
                    "<img alt=broken src='data:image/png;base64,A'><img src='$embedded'>" +
                    "<img alt=large src='data:image/png;base64,${"A".repeat(12 * 1024 * 1024)}'>",
            )
            val page = checkNotNull(state.page)
            assertNull(state.error)
            assertEquals(1, page.pictures.size)
            assertEquals("Notes damaged broken large", Jsoup.parse(page.html).body().text())
            assertFalse(HTML_PICTURES_LINK in page.html)
        }

    /** One tap fetches each waiting picture once and shows them together. */
    @Test fun oneDownloadBringsEveryWaitingPicture() =
        runTest {
            val asked = mutableListOf<Set<String>>()
            val state = state { request -> picture.also { asked += request.websites } }
            state.open(linked(2) + "<img src='https://b.example/x'>")
            state.allowAndDownload()
            assertEquals(3, state.shown())
            assertTrue(state.waiting.isEmpty())
            assertFalse(state.downloading)
            assertEquals(List(3) { setOf("a.example", "b.example") }, asked)
            state.allowAndDownload()
            assertEquals("nothing is left to ask for", 3, requested.size)
        }

    /** One answer holds for later files of the same account, for exactly the websites it named. */
    @Test fun anAllowedWebsiteIsNotAskedAboutAgain() =
        runTest {
            val first = state()
            first.open(linked(1))
            first.download()
            assertTrue("no request without an answer", requested.isEmpty())
            first.allowAndDownload()
            val later = state()
            later.open(linked(2) + "<img src='https://x.a.example/y'><img src='https://b.example/z'>")
            assertEquals(listOf("x.a.example", "b.example"), later.websitesToAllow)
            requested.clear()
            later.download()
            assertEquals(listOf("https://a.example/0", "https://a.example/1"), requested)
            assertEquals(listOf("x.a.example", "b.example"), later.waiting.map { it.website })
            val other = state(account = "other")
            other.open(linked(1))
            assertFalse("another account decides for itself", other.canDownload)
        }

    /** A failure leaves the picture waiting, so the button stays. */
    @Test fun failedPicturesKeepTheirBoxAndCanBeTriedAgain() =
        runTest {
            var broken = true
            val state = state { request -> picture.takeUnless { broken && request.url.endsWith("/0") } }
            state.open(linked(2))
            state.allowAndDownload()
            assertEquals(1, state.shown())
            assertEquals(listOf("https://a.example/0"), state.waiting.map { it.url })
            assertTrue("the box offers another try", "\"Retry\"" in checkNotNull(state.page).html)
            broken = false
            state.allowAndDownload()
            assertEquals(2, state.shown())
            assertTrue(state.waiting.isEmpty())
        }

    /** A picture may move to any allowed website of its page, also to one whose own pictures already arrived. */
    @Test fun aRetryMayMoveToAWebsiteThatIsDone() =
        runTest {
            val websites = mutableListOf<Set<String>>()
            val state =
                state { request ->
                    websites += request.websites
                    picture.takeUnless { "a.example" in request.url }
                }
            allowed.allow("account", listOf("a.example", "b.example", "elsewhere.example"))
            state.open(linked(1) + "<img src='https://b.example/1'><img src='https://c.example/1'>")
            state.download()
            state.download()
            assertEquals(3, requested.size)
            assertEquals(setOf(setOf("a.example", "b.example")), websites.toSet())
        }

    /** Only the page as the file opened gives the still for chat: no downloaded picture and no button for one. */
    @Test fun theOpeningPageIsTheOneBeforeAnyDownload() =
        runTest {
            val state = state()
            state.open("<img src='$embedded'><img src='https://a.example/1'>")
            val opened = checkNotNull(state.openingPage)
            assertEquals("only the picture in the file", 1, opened.pictures.size)
            assertTrue("the icon is hidden", "visibility:hidden" in opened.html)
            assertFalse("the reader keeps its button", "visibility:hidden" in checkNotNull(state.page).html)
            state.allowAndDownload()
            assertEquals(2, state.shown())
            assertSame(opened, state.openingPage)
            state.reset()
            assertNull(state.openingPage)
            state.open("<img src='$embedded'>")
            assertSame("nothing to leave out", state.page, state.openingPage)
        }

    /** An answer without a picture costs nothing, so one download reaches the picture behind it. */
    @Test fun deadAddressesDoNotSpendTheDownloadLimit() =
        runTest {
            val state = state { request -> picture.takeIf { request.url.endsWith("/8") } }
            state.open(linked(9))
            state.allowAndDownload()
            assertEquals(9, requested.size)
            assertEquals(1, state.shown())
        }

    /** When every download ends early, each one goes on with the pictures that were tried least. */
    @Test fun picturesThatFailedMostAreAskedForLast() =
        runTest {
            var now = 0L
            // Each picture uses up the time for decoding, so that a download stops after it.
            installSlowDecoder { now += TimeUnit.SECONDS.toNanos(16) }
            val state = state(nanoTime = { now }) { picture.copyOf(20) }
            state.open(linked(3))
            repeat(6) { state.allowAndDownload() }
            assertEquals(List(2) { listOf(0, 1, 2) }.flatten().map { "https://a.example/$it" }, requested)
        }

    /** What a failed or cancelled request transferred is gone for this page. */
    @Test fun failedAndCancelledTransfersSpendTheDownloadLimit() =
        runTest {
            val limits = mutableListOf<Int>()
            var cancelling = false
            val reached = CompletableDeferred<Unit>()
            val state =
                state { request ->
                    limits += request.maxBytes
                    request.transferred = request.maxBytes - 1
                    if (cancelling) {
                        reached.complete(Unit)
                        awaitCancellation()
                    }
                    null
                }
            state.open(linked(1))
            state.allowAndDownload()
            cancelling = true
            val download = launch { state.allowAndDownload() }
            reached.await()
            download.cancelAndJoin()
            cancelling = false
            repeat(4) { state.allowAndDownload() }
            assertEquals(List(4) { HTML_PICTURE_MAX_BYTES } + 4 + 1, limits)
            assertTrue(limits.sumOf { it - 1 } <= HTML_LINKED_MAX_BYTES)
        }

    /** The limit for one page covers all its pictures together. */
    @Test fun aPageDownloadsAtMostItsLimit() =
        runTest {
            val limits = mutableListOf<Int>()
            val state = state { request -> ByteArray(request.maxBytes).also { limits += request.maxBytes } }
            state.open("<p>x</p>" + linked(6))
            state.allowAndDownload()
            assertEquals(List(4) { HTML_PICTURE_MAX_BYTES }, limits)
            assertTrue("nothing more may be asked for", state.waiting.isEmpty())
            assertFalse(HTML_PICTURES_LINK in checkNotNull(state.page).html)
        }

    /** Asking again for a picture that is too large cannot help. */
    @Test fun aLinkedPictureThatIsTooLargeIsNotOfferedAgain() =
        runTest {
            val state = state { request -> null.also { request.tooLarge = true } }
            state.open("<img src='https://a.example/0' alt=Roses>")
            state.allowAndDownload()
            assertTrue(state.waiting.isEmpty())
            val html = checkNotNull(state.page).html
            assertTrue("Roses" in html)
            assertFalse(HTML_PICTURES_LINK in html)
            assertNull(state.error)
        }

    /** Pictures that cannot be shown leave nothing of their own, so a page of nothing else opens as an error. */
    @Test fun aPageOfOnlyUnusablePicturesIsAnError() =
        runTest {
            val state = state { request -> null.also { request.tooLarge = true } }
            state.open(linked(1))
            assertNull(state.error)
            state.allowAndDownload()
            assertEquals(HtmlReaderError.Unavailable, state.error)
            state.reset()
            state.open("<img src='data:image/png;base64,AAAA'>")
            assertEquals(HtmlReaderError.Unavailable, state.error)
        }

    /** A download that does not fit in memory costs one picture, which can be tried again. */
    @Test fun runningOutOfMemoryDuringADownloadCostsOnePicture() =
        runTest {
            val state = state { request -> if (request.url.endsWith("/0")) throw OutOfMemoryError() else picture }
            state.open(linked(2))
            state.allowAndDownload()
            assertEquals(1, state.shown())
            assertEquals(listOf("https://a.example/0"), state.waiting.map { it.url })
            assertNull(state.error)
        }

    /** Once the time for decoding is used up, the file's other pictures are not read either. */
    @Test fun embeddedPicturesAreNotReadAfterTheTimeRanOut() =
        runTest {
            var now = 0L
            var clockReads = 0
            installSlowDecoder { now += TimeUnit.SECONDS.toNanos(8) }
            val state =
                state(
                    nanoTime = {
                        clockReads++
                        now
                    },
                )
            state.open("<img src='$embedded'>".repeat(6))
            assertEquals(2, state.shown())
            assertEquals("each picture that is read takes the time twice", 4, clockReads)
        }

    /** Once the time for decoding is used up nothing more is requested, and the next tap goes on from there. */
    @Test fun picturesLeftWhenTimeRunsOutStayWaiting() =
        runTest {
            var now = 0L
            installSlowDecoder { now += TimeUnit.SECONDS.toNanos(8) }
            val state = state(nanoTime = { now })
            state.open(linked(5))
            for ((requests, shown) in listOf(2 to 2, 4 to 4, 5 to 5)) {
                state.allowAndDownload()
                assertEquals(requests, requested.size)
                assertEquals(shown, state.shown())
                assertEquals(5 - shown, state.waiting.size)
            }
            assertFalse("wn-document-link" in checkNotNull(state.page).html)
        }

    /** Websites that do not answer cannot hold back a picture that arrived, and get their turn again after the rest. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun oneDownloadEndsInTimeAndShowsWhatArrived() =
        runTest {
            val clock = { TimeUnit.MILLISECONDS.toNanos(testScheduler.currentTime) }
            val state =
                state(nanoTime = clock) { request ->
                    if (!request.url.endsWith("/0")) delay(25_000)
                    picture.takeIf { request.url.endsWith("/0") }
                }
            state.open(linked(6))
            state.allowAndDownload()
            assertEquals(60_000, testScheduler.currentTime)
            assertEquals((0..3).map { "https://a.example/$it" }, requested)
            assertEquals(1, state.shown())
            assertEquals(5, state.waiting.size)
            assertFalse(state.downloading)
            state.allowAndDownload()
            assertEquals((listOf(0, 1, 2, 3) + listOf(4, 5, 1)).map { "https://a.example/$it" }, requested)
        }

    /** One website that never answers takes one turn before the pictures of the others, wherever they stand. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun picturesOfAFailingWebsiteWaitForTheOthers() =
        runTest {
            val clock = { TimeUnit.MILLISECONDS.toNanos(testScheduler.currentTime) }
            val state =
                state(nanoTime = clock) { request ->
                    if ("dead" in request.url) delay(20_000)
                    picture.takeIf { "dead" !in request.url }
                }
            val dead = (0 until 5).joinToString("") { "<img src='https://dead.example/$it'>" }
            state.open(dead + linked(2))
            state.allowAndDownload()
            val first = listOf("https://dead.example/0", "https://a.example/0", "https://a.example/1")
            assertEquals(first, requested.take(3))
            assertEquals(2, state.shown())
            assertEquals(5, state.waiting.size)
        }

    /** A decoder that is busy or still starting costs no picture, and a damaged one is settled at once. */
    @Test fun aBusyDecoderIsAskedAgain() =
        runTest {
            var refusals = 0
            IsolatedMediaDecoder.installTestTransport(
                object : MediaDecodeTransport by TestMediaDecodeTransport {
                    override fun decode(
                        bytes: ByteArray,
                        edge: Int,
                        oriented: Boolean,
                        operation: Int,
                    ) = if (refusals-- > 0) null else TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                },
            )
            val state = state { if (it.url.endsWith("/1")) byteArrayOf(1) else picture }
            refusals = 1
            state.open("<img src='$embedded'>" + linked(2))
            assertEquals(1, state.shown())
            refusals = 1
            state.allowAndDownload()
            assertEquals(2, state.shown())
            assertTrue(state.waiting.isEmpty())
        }

    /** A picture that was still being decoded when the time ran out is not taken for a damaged one. */
    @Test fun aPictureCutOffByTheTimeLimitStaysWaiting() =
        runTest {
            var now = 0L
            installSlowDecoder { now += TimeUnit.SECONDS.toNanos(1) }
            val state =
                state(nanoTime = { now }) {
                    now += TimeUnit.MILLISECONDS.toNanos(59_500)
                    byteArrayOf(1)
                }
            state.open(linked(2))
            state.allowAndDownload()
            assertEquals("the time limit covers decoding", 1, requested.size)
            assertEquals(2, state.waiting.size)
        }

    /** A decoder that calls [work] before each picture. */
    private fun installSlowDecoder(work: () -> Unit) =
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): Bitmap? {
                    work()
                    return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                }
            },
        )

    /** No request follows a cancelled one and the page stays as it was. */
    @Test fun cancellingStopsAfterTheRunningRequestAndChangesNothing() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val state =
                state { request ->
                    if (request.url.endsWith("/1")) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                    picture
                }
            state.open(linked(3))
            val before = state.page
            val download = launch { state.allowAndDownload() }
            started.await()
            download.cancelAndJoin()
            assertEquals(2, requested.size)
            assertSame(before, state.page)
            assertEquals(3, state.waiting.size)
            assertFalse(state.downloading)
        }

    /** The request ends by itself, but its page is gone. */
    @Test fun lateResultsAreDropped() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val state = state { picture.also { release.await() } }
            state.open(linked(2))
            val before = state.page
            val download = async { state.allowAndDownload() }
            while (requested.isEmpty()) kotlinx.coroutines.yield()
            current = false
            release.complete(Unit)
            download.await()
            assertEquals("no further request", 1, requested.size)
            assertSame(before, state.page)
            state.open("<p>other</p>")
            assertSame(before, state.page)
        }

    /** Pictures of one file may share a decoder with each other, those of websites with nothing at all. */
    @Test fun everyPictureIsDecodedInItsOwnTrust() =
        runTest {
            val domains = mutableListOf<MediaTrustDomain>()
            val retired = mutableListOf<MediaTrustDomain>()
            IsolatedMediaDecoder.installTestTransport(
                object : MediaDecodeTransport by TestMediaDecodeTransport {
                    override fun decode(
                        bytes: ByteArray,
                        edge: Int,
                        oriented: Boolean,
                        operation: Int,
                    ): Bitmap? {
                        domains += MediaTrustScope.current()
                        return TestMediaDecodeTransport.decode(bytes, edge, oriented, operation)
                    }

                    override fun retireDomain(domain: MediaTrustDomain) {
                        retired += domain
                    }
                },
            )
            val html = "<img src='$embedded'><img src='$embedded'>" + linked(1)
            val state = state()
            state.open(html)
            state.allowAndDownload()
            state.open(html)
            assertEquals(5, domains.size)
            assertTrue(domains[0] is MediaTrustDomain.DocumentSession)
            assertEquals(domains[0], domains[1])
            assertEquals(MediaTrustDomain.Unique, domains[2])
            assertNotEquals("another opening is another session", domains[0], domains[3])
            assertEquals(listOf(domains[0], domains[3]), retired)
        }

    /** A file that cannot be read shows the normal error instead of a page. */
    @Test fun textThatCannotBeReadEndsInTheErrorState() =
        runTest {
            val state = state()
            state.open(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(byteArrayOf(0, 1, 2, 0))))
            assertNotNull(state.error)
            assertNull(state.page)
            state.reset()
            state.open("<p>x</p>")
            assertNull(state.error)
            assertNotNull(state.page)
        }
}
