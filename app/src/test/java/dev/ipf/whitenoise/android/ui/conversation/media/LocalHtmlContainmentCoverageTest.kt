package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards the sole WebView construction/loading boundary and its fail-closed capabilities. */
class LocalHtmlContainmentCoverageTest {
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
        val users = appMainKotlinFiles().filter { "INERT_READER_MIME" in it.readText() }
        assertEquals(setOf("VerifiedAttachment.kt", "MediaFileAccess.kt"), users.map { it.name }.toSet())
        val access = users.single { it.name == "MediaFileAccess.kt" }.readText()
        val reader = access.functionBody("readForTextReader")
        assertTrue("source.requirePreview(INERT_READER_MIME)" in reader)
        assertEquals(1, access.split("requirePreview(").size - 1)
        val literalRequest = Regex("(requirePreview|permitsPreview)\\(\"text/plain")
        val otherRequests = appMainKotlinFiles().filter { literalRequest.containsMatchIn(it.readText()) }
        assertEquals(emptyList<String>(), otherRequests.map { it.name })
    }
}
