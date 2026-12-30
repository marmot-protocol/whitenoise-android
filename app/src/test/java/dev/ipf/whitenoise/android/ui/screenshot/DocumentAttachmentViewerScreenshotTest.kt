package dev.ipf.whitenoise.android.ui.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.ui.conversation.PlaybackDialog
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentAttachmentKind
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentLinkConfirmation
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentLoading
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSource
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentViewerError
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentViewerFrame
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlDocumentState
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlPictureBar
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlPictureLabels
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlPictureWebsites
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlReaderBytes
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlReaderError
import dev.ipf.whitenoise.android.ui.conversation.media.LocalHtmlPolicy
import dev.ipf.whitenoise.android.ui.conversation.media.LocalHtmlView
import dev.ipf.whitenoise.android.ui.conversation.media.PdfPageImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class DocumentAttachmentViewerScreenshotTest : ShotsComposeV2Test() {
    @Test fun pdfLoadingLight() =
        render(
            "pdf_loading_light",
            DocumentAttachmentKind.Pdf,
            dark = false,
        ) {
            DocumentLoading()
        }

    @Test fun pdfPagesDark() =
        render("pdf_pages_dark", DocumentAttachmentKind.Pdf) {
            Text("3 / 12", color = Color.White, modifier = Modifier.padding(16.dp))
            val bitmap =
                remember {
                    Bitmap.createBitmap(300, 420, Bitmap.Config.ARGB_8888).apply {
                        eraseColor(android.graphics.Color.WHITE)
                        val paint =
                            Paint().apply {
                                color = android.graphics.Color.BLACK
                                textSize = 18f
                                isAntiAlias = true
                            }
                        Canvas(this).apply {
                            drawText("Community meeting notes", 16f, 42f, paint)
                            paint.textSize = 12f
                            drawText("Saturday · Local library", 16f, 72f, paint)
                        }
                    }
                }
            PdfPageImage(bitmap, "Page 3 of 12")
        }

    @Test fun pdfErrorLargeRtl() =
        render("pdf_error_large_rtl", DocumentAttachmentKind.Pdf, rtl = true, font = 1.5f) {
            DocumentViewerError(R.string.document_pdf_unavailable, {}, {})
        }

    @Test fun htmlRenderedNotice() =
        render("html_rendered_notice", DocumentAttachmentKind.Html) {
            Text(
                stringResource(R.string.document_html_omitted),
                color = Color.White,
                modifier = Modifier.padding(12.dp),
            )
            // Robolectric covers native chrome, not Chromium layout or document-directed networking.
            val document =
                remember {
                    runBlocking {
                        LocalHtmlPolicy.sanitize("<h1>Meeting notes</h1><p>Bring a book.</p><img src=x>")
                    }
                }

            LocalHtmlView(document, Modifier.fillMaxSize(), {}, {})
        }

    /** The bar names the only website. */
    @Test fun htmlPicturesFromOneWebsite() = renderPictures("html_pictures_one_site", List(3) { "example.com" })

    /** The bar counts several websites, in the light theme. */
    @Test fun htmlPicturesFromSeveralWebsites() =
        renderPictures(
            "html_pictures_several_sites",
            listOf("example.com", "example.org", "example.net"),
            dark = false,
        )

    /** The light, dark and black themes draw the same bar. */
    @Test fun htmlPicturesFromOneWebsiteLight() {
        renderPictures("html_pictures_one_site_light", List(3) { "example.com" }, dark = false)
    }

    /** See [htmlPicturesFromOneWebsiteLight]. */
    @Test fun htmlPicturesFromOneWebsiteAmoled() {
        renderPictures("html_pictures_one_site_amoled", List(3) { "example.com" }, amoled = true)
    }

    /** A failed download with the outlined black theme. */
    @Test fun htmlPicturesFailedAmoled() {
        renderPictures("html_pictures_failed_amoled", List(2) { "example.com" }, amoled = true, failed = true)
    }

    /** Large text from right to left puts the button below. */
    @Test fun htmlPicturesLargeRtl() {
        renderPictures("html_pictures_large_rtl", listOf("pictures.example.com"), rtl = true, font = 1.5f)
    }

    /** The button is busy during a download. */
    @Test fun htmlPicturesDownloading() {
        val state = pictureState(listOf("example.com", "example.com")) { awaitCancellation() }
        composeRule.mainClock.autoAdvance = false
        val download = CoroutineScope(Dispatchers.Unconfined).launch { state.download() }
        render("html_pictures_downloading", DocumentAttachmentKind.Html) { HtmlPictureBar(state) {} }
        download.cancel()
    }

    /** The list of websites to confirm. */
    @Test fun htmlPictureWebsites() {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true) {
                HtmlPictureWebsites(listOf("example.com", "images.example.org", "example.net"), {}, {})
            }
        }
        composeRule.waitForIdle()
        captureScreenRoboImage("src/test/snapshots/document_html_picture_websites.png")
    }

    /** A name too long for the bar, in the black theme, from right to left and with the largest text. */
    @Test fun htmlPictureLongWebsiteLargeRtl() {
        RuntimeEnvironment.setFontScale(2f)
        val website = "pictures-of-the-community-garden.and-everything-that-grows-there.example.org"
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true, amoled = true, layoutDirection = LayoutDirection.Rtl) {
                HtmlPictureWebsites(listOf(website), {}, {})
            }
        }
        composeRule.waitForIdle()
        captureScreenRoboImage("src/test/snapshots/document_html_picture_long_website_large_rtl.png")
    }

    /** The bar over a page that names one picture on each of [websites]. */
    private fun renderPictures(
        name: String,
        websites: List<String>,
        dark: Boolean = true,
        amoled: Boolean = false,
        rtl: Boolean = false,
        font: Float = 1f,
        failed: Boolean = false,
    ) {
        val state = pictureState(websites) { null }
        if (failed) runBlocking { state.download() }
        render(name, DocumentAttachmentKind.Html, dark = dark, amoled = amoled, rtl = rtl, font = font) {
            // A dialog starts again from the system's text size.
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, font)) { HtmlPictureBar(state) {} }
        }
    }

    /** A page state waiting for the given pictures. */
    private fun pictureState(
        websites: List<String>,
        fetch: suspend () -> ByteArray?,
    ) = HtmlDocumentState(
        account = "account",
        file = "file",
        labels = HtmlPictureLabels("Picture not included", "Picture not downloaded"),
        isCurrent = { true },
        sourcePicture = { "" },
        fetch = { fetch() },
    ).also { state ->
        val html = websites.withIndex().joinToString("") { (index, site) -> "<img src='https://$site/$index'>" }
        runBlocking { state.open(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray()))) }
    }

    @Test fun htmlSourceLight() =
        render("html_source_light", DocumentAttachmentKind.Html, source = true, dark = false) {
            DocumentSource("<h1>Meeting notes</h1>\n<p>Bring a book.</p>", "meeting.html")
        }

    @Test fun htmlSourceLargeRtl() =
        render("html_source_large_rtl", DocumentAttachmentKind.Html, source = true, rtl = true, font = 1.5f) {
            DocumentSource("<h1>Meeting notes</h1>\n<p>Bring a book.</p>", "meeting.html")
        }

    @Test fun htmlError() =
        render(
            "html_error",
            DocumentAttachmentKind.Html,
        ) {
            DocumentViewerError(HtmlReaderError.Unavailable.message, null, {})
        }

    /** A failed download can be retried, unlike a refused or oversized file. */
    @Test fun htmlDownloadError() =
        render("html_download_error", DocumentAttachmentKind.Html) {
            DocumentViewerError(HtmlReaderError.DownloadFailed.message, {}, {})
        }

    @Test fun linkConfirmation() {
        composeRule.setContent {
            WhiteNoiseTheme { DocumentLinkConfirmation("https://example.org/meeting-notes", {}, {}) }
        }
        composeRule.waitForIdle()
        captureScreenRoboImage("src/test/snapshots/document_link_confirm.png")
    }

    /** Staged documents hide Share, More options and Open in another app. */
    @Test fun stagedPdfLoadingHidesSharingActions() =
        render(
            null,
            DocumentAttachmentKind.Pdf,
            dark = false,
            staged = true,
        ) { DocumentLoading() }

    @Test fun stagedPdfErrorDark() =
        render(
            "staged_pdf_error_dark",
            DocumentAttachmentKind.Pdf,
            staged = true,
        ) { DocumentViewerError(R.string.document_pdf_unavailable, {}) }

    private fun render(
        name: String?,
        kind: DocumentAttachmentKind,
        source: Boolean = false,
        dark: Boolean = true,
        rtl: Boolean = false,
        font: Float = 1f,
        staged: Boolean = false,
        amoled: Boolean = false,
        body: @Composable ColumnScope.() -> Unit,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = font,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                val extension = if (kind == DocumentAttachmentKind.Pdf) "pdf" else "html"
                PlaybackDialog(
                    {
                    },
                    properties =
                        DialogProperties(
                            usePlatformDefaultWidth = false,
                            decorFitsSystemWindows = false,
                        ),
                ) {
                    Box(Modifier.fillMaxSize().testTag("document-viewer")) {
                        DocumentViewerFrame(
                            "community-meeting-notes-with-a-long-filename.$extension",
                            kind,
                            source,
                            false,
                            {},
                            if (staged) null else ({}),
                            if (staged) null else ({}),
                            if (staged) null else ({}),
                            {},
                            body,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        if (staged) {
            composeRule.onNodeWithContentDescription("Share").assertDoesNotExist()
            composeRule.onNodeWithContentDescription("More options").assertDoesNotExist()
            composeRule.onNodeWithText("Open in another app").assertDoesNotExist()
        }
        val extension = if (kind == DocumentAttachmentKind.Pdf) "pdf" else "html"
        composeRule.onNodeWithText("community-meeting-notes-with-a-long-filename.$extension").assertIsDisplayed()
        if (name == null) return
        composeRule.onNodeWithTag("document-viewer").captureRoboImage("src/test/snapshots/document_$name.png")
    }
}
