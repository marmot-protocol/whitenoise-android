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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.PlaybackDialog
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentAttachmentKind
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentLinkConfirmation
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentLoading
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSource
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentViewerError
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentViewerFrame
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlPictureProgress
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlPictureWebsites
import dev.ipf.whitenoise.android.ui.conversation.media.HtmlReaderError
import dev.ipf.whitenoise.android.ui.conversation.media.PdfPageImage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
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

    /** The page keeps the whole reader while pictures arrive under the spinner of a loading chat photo. */
    @Test fun htmlPicturesDownloading() {
        composeRule.mainClock.autoAdvance = false
        render(null, DocumentAttachmentKind.Html, amoled = true) {
            Box(Modifier.fillMaxSize()) { HtmlPictureProgress(Modifier.align(Alignment.Center)) }
        }
        composeRule.mainClock.advanceTimeBy(600)
        captureScreenRoboImage("src/test/snapshots/document_html_pictures_downloading.png")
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

    /** The longest names wrap, in the black theme, from right to left and with the largest text. */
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
