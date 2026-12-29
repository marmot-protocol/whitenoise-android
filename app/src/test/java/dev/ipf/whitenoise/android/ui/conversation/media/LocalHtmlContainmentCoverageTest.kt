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

/** Guards the sole WebView construction/loading boundary and its fail-closed capabilities. */
class LocalHtmlContainmentCoverageTest {
    @get:Rule val temporary = TemporaryFolder()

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
            "blockNetworkImage = true",
            "safeBrowsingEnabled = false",
            "WebSettings.LOAD_NO_CACHE",
            "403",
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
        val owner =
            appModuleSource(
                (
                    "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/DocumentAttachm" +
                        "entViewer.kt"
                ),
            )
        assertTrue("LocalHtmlPolicy.sanitize(decoded.text)" in owner)
        assertTrue("if (actions.isCurrent()) openMarkdownLink" in owner)
        val manifest = appModuleSource("src/main/AndroidManifest.xml").replace(Regex("\\s+"), " ")
        assertTrue(
            "android:name=\"android.webkit.WebView.MetricsOptOut\" android:value=\"true\"" in manifest,
        )
    }

    /** Text that another app could run is readable here only because this one read path never runs it. */
    @Test fun activeTextIsReadOnlyThroughTheInertReader() {
        val users = appMainKotlinFiles().filter { "InertReading" in it.readText() }
        assertEquals(setOf("VerifiedAttachment.kt", "MediaFileAccess.kt"), users.map { it.name }.toSet())
        val access = users.single { it.name == "MediaFileAccess.kt" }.readText()
        val reader = access.functionBody("readForTextReader")
        assertTrue("source.requireInertReading()" in reader)
        assertEquals(1, access.split("InertReading()").size - 1)
        val callers = appMainKotlinFiles().filter { "readForTextReader(" in it.readText() }
        assertEquals(setOf("MediaFileAccess.kt", "ComposerDocumentReader.kt"), callers.map { it.name }.toSet())
        assertEquals(2, access.split("readForTextReader(").size - 1)
        assertTrue("readForTextReader(" in access.functionBody("loadTextReaderBytes"))
        val loaders = appMainKotlinFiles().filter { "loadTextReaderBytes(" in it.readText() }
        assertEquals(setOf("MediaFileAccess.kt", "MediaFileBubble.kt"), loaders.map { it.name }.toSet())
        assertEquals(1, access.split("loadTextReaderBytes(").size - 1)
        val bubble = loaders.single { it.name == "MediaFileBubble.kt" }.readText()
        assertEquals(2, bubble.split("loadTextReaderBytes(").size - 1)
        val readerLoads = bubble.split("loadBytes = { loadTextReaderBytes(").size - 1
        assertEquals("only a reader may load active text", 2, readerLoads)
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
}
