package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPreviewRefusedException
import dev.ipf.whitenoise.android.media.permitsPreview
import dev.ipf.whitenoise.android.state.verifiedTestText
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val MEDIA_SOURCES = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media"

/** Guards the sole WebView construction/loading boundary and its fail-closed capabilities. */
class LocalHtmlContainmentCoverageTest {
    @get:Rule val temporary = TemporaryFolder()

    /** The reader is the only place that gives sender markup to a browser. */
    @Test fun senderMarkupCannotReachAnotherBrowserEntryPoint() {
        val loaders = appMainKotlinFiles().filter { "loadDataWithBaseURL(" in it.readText() }
        assertEquals(listOf("LocalHtmlView.kt"), loaders.map { it.name })
        val source = loaders.single().readText()
        for (guard in listOf(
            "document: LocalHtmlDocument",
            "javaScriptEnabled = false",
            "domStorageEnabled = false",
            "allowFileAccess = false",
            "allowContentAccess = false",
            "blockNetworkLoads = true",
            "safeBrowsingEnabled = false",
            "WebSettings.LOAD_NO_CACHE",
            "document.pictureResponse(request).takeUnless {",
            "WebResourceResponse = deniedHtmlResponse()",
            "request.hasGesture()",
            "documentPending.compareAndSet(true, false)",
            "document.destination(",
            "request.deny()",
            "destroy()",
            "setOnLongClickListener { true }",
        )) {
            assertTrue(
                guard,
                guard in source,
            )
        }
        assertTrue("loadDataWithBaseURL(null, document.html" in source)
        assertEquals(2, source.split("fun shouldInterceptRequest(").size - 1)
        assertTrue("LocalHtmlPolicy.sanitize(text, lifted.origin" in mediaSource("HtmlDocumentState.kt"))
        assertTrue("if (actions.isCurrent()) openMarkdownLink" in mediaSource("HtmlDocumentReader.kt"))
        val manifest = appModuleSource("src/main/AndroidManifest.xml").replace(Regex("\\s+"), " ")
        assertTrue(
            "android:name=\"android.webkit.WebView.MetricsOptOut\" android:value=\"true\"" in manifest,
        )
    }

    /**
     * Pictures may paint because the browser still has no network and each one is an answer from this app: the exact
     * address of a picture it drew itself, asked for by the page and not as a page. Nothing else gets more than a 403.
     */
    @Test fun picturesReachTheBrowserOnlyAsThisAppsOwnAnswers() {
        val responses = appMainKotlinFiles().filter { "WebResourceResponse(" in it.readText() }
        assertEquals(listOf("LocalHtmlResponses.kt"), responses.map { it.name })
        val answers = responses.single().readText()
        assertEquals(2, answers.split(" WebResourceResponse(").size - 1)
        assertTrue("HTTP_FORBIDDEN" in answers.substringAfter("deniedHtmlResponse() =").substringBefore("internal"))
        val picture = answers.functionBody("pictureResponse")
        for (guard in listOf(
            "!it.isForMainFrame && it.method == \"GET\"",
            "pictures[it.url.toString()]",
            "?: return deniedHtmlResponse()",
            "ByteArrayInputStream(picture.bytes)",
        )) {
            assertTrue(guard, guard in picture)
        }
        // A picture's bytes can only be made by encoding decoded pixels.
        assertTrue("class ReencodedPicture private constructor(" in mediaSource("HtmlPictureDecoder.kt"))
        val makers = appMainKotlinFiles().filter { Regex("ReencodedPicture(\\.of)?\\(").containsMatchIn(it.readText()) }
        assertEquals(listOf("HtmlPictureDecoder.kt"), makers.map { it.name })
        val maker = makers.single().readText().functionBody("of")
        assertTrue("pixels.compress(format, QUALITY, output)" in maker)
        assertTrue("if (complete) output.toByteArray() else null" in maker)
        assertTrue("return ReencodedPicture(mimeType, bytes)" in maker)
        // The page's own policy names this opening's address and never data: or another scheme.
        val policies = appMainKotlinFiles().filter { "img-src" in it.readText() }
        assertEquals(listOf("LocalHtmlPolicy.kt"), policies.map { it.name })
        val sources = Regex("img-src ([^;]*);").findAll(policies.single().readText()).map { it.groupValues[1] }
        assertEquals(listOf("\$origin"), sources.toList())
        assertFalse("data: in img-src", sources.any { "data:" in it })
    }

    /** Only an allowed website is asked for its pictures, and only the checked HTTPS path carries the request. */
    @Test fun linkedPicturesAreRequestedOnlyFromAllowedWebsites() {
        val callers = appMainKotlinFiles().filter { "fetchHtmlPicture(" in it.readText() }
        assertEquals(setOf("HtmlPictureDownload.kt", "HtmlDocumentState.kt"), callers.map { it.name }.toSet())
        val state = mediaSource("HtmlDocumentState.kt")
        assertEquals(1, state.split(" fetch(").size - 1)
        assertTrue(" fetch(request)" in state.functionBody("fetchCounted"))
        assertEquals("one definition and one call", 2, state.split("fetchCounted(").size - 1)
        assertTrue("fetchCounted(request)" in state.functionBody("fetchAll"))
        assertEquals("one definition and one call", 2, state.split("fetchAll(").size - 1)
        val onlyAllowed = "fetchAll(waiting.filter { allowed.allows(account, it.website) })"
        assertTrue(onlyAllowed in state.functionBody("download"))
        val reader = mediaSource("HtmlDocumentReader.kt")
        assertEquals(1, reader.split("state.download()").size - 1)
        assertTrue("if (session.requests == 0) return@LaunchedEffect" in reader.functionBody("HtmlPictureDownloads"))
        // Only the confirmation in the dialog allows a website.
        val allowing = appMainKotlinFiles().filter { ".allowWebsites()" in it.readText() }
        assertEquals(listOf("HtmlDocumentReader.kt"), allowing.map { it.name })
        assertEquals(1, reader.split(".allowWebsites()").size - 1)
        val confirmation = reader.functionBody("HtmlReaderDialogs").substringAfter("HtmlPictureWebsites(")
        assertTrue(".allowWebsites()" in confirmation.substringAfter("onConfirm = {"))
        val download = mediaSource("HtmlPictureDownload.kt")
        assertTrue("SafeHttpsGet.get(" in download)
        assertTrue("hostAllowed = { isNamedWebsite(it, request.websites) }" in download)
        assertTrue("registerCancellation = {" in download)
    }

    /** Text that another app could run is readable here only because this one read path never runs it. */
    @Test fun activeTextIsReadOnlyThroughTheInertReader() {
        val users = appMainKotlinFiles().filter { "InertReading" in it.readText() }
        assertEquals(
            setOf("VerifiedAttachment.kt", "MediaFileAccess.kt", "HtmlFileAccess.kt"),
            users.map { it.name }.toSet(),
        )
        val access = users.single { it.name == "MediaFileAccess.kt" }.readText()
        val htmlAccess = users.single { it.name == "HtmlFileAccess.kt" }.readText()
        val inertReaders =
            listOf(
                Triple("readForTextReader", "MediaFileAccess.kt", access),
                Triple("readForHtmlReader", "HtmlFileAccess.kt", htmlAccess),
            )
        for ((inertReader, file, code) in inertReaders) {
            assertTrue("source.requireInertReading()" in code.functionBody(inertReader))
            assertEquals(1, code.split("InertReading()").size - 1)
            val callers = appMainKotlinFiles().filter { "$inertReader(" in it.readText() }
            assertEquals(setOf(file, "ComposerDocumentReader.kt"), callers.map { it.name }.toSet())
        }
        assertEquals(2, htmlAccess.split("readForHtmlReader(").size - 1)
        assertTrue("readForHtmlReader(" in htmlAccess.functionBody("withHtmlReaderBytes"))
        assertEquals(2, access.split("readForTextReader(").size - 1)
        assertTrue("readForTextReader(" in access.functionBody("loadTextReaderBytes"))
        val loaders = appMainKotlinFiles().filter { "loadTextReaderBytes(" in it.readText() }
        assertEquals(setOf("MediaFileAccess.kt", "MediaFileBubble.kt"), loaders.map { it.name }.toSet())
        val lenders = appMainKotlinFiles().filter { "withHtmlReaderBytes(" in it.readText() }
        assertEquals(setOf("HtmlFileAccess.kt", "MediaFileBubble.kt"), lenders.map { it.name }.toSet())
        assertEquals(1, access.split("loadTextReaderBytes(").size - 1)
        val bubble = loaders.single { it.name == "MediaFileBubble.kt" }.readText()
        assertEquals(1, bubble.split("loadTextReaderBytes(").size - 1)
        assertEquals(1, bubble.split("withHtmlReaderBytes(").size - 1)
        assertTrue("withHtmlBytes = { withHtmlReaderBytes(" in bubble)
        val readerLoads = bubble.split("loadBytes = { loadTextReaderBytes(").size - 1
        assertEquals("only a reader may load active text", 1, readerLoads)
        val active = verifiedTestText("page.html").copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
        for (decoder in listOf("text/plain", "text/html", "text/*", "application/json", "application/pdf", "image/*")) {
            assertFalse("active text must not reach $decoder", active.permitsPreview(decoder))
        }
    }

    /** The production PDF path refuses active text before it writes the copy that the renderer would open. */
    @Test fun activeTextNeverReachesThePdfRenderer() =
        runTest {
            val active = verifiedTestText("page.html").copy(openClass = AttachmentOpenClassFfi.RUNS_CODE)
            val page = AttachmentPlaintext.Bytes("<p>garden</p>".toByteArray(), active)
            var rendered = false
            val refusal = runCatching { withPrivatePdfFile(temporary.root, { page }) { rendered = true } }
            assertEquals(AttachmentPreviewRefusedException::class, refusal.exceptionOrNull()?.let { it::class })
            assertFalse("active text reached the PDF renderer", rendered)
            assertTrue("active text was copied for the renderer", temporary.root.list().isNullOrEmpty())
        }

    /** The source text of the media file [name]. */
    private fun mediaSource(name: String) = appModuleSource("$MEDIA_SOURCES/$name")
}
