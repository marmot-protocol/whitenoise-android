package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.webkit.WebView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.createBitmap
import dev.ipf.whitenoise.android.media.MediaPipeline
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Longest edge of a page's still: the largest size the encrypted display thumbnails keep, so text stays sharp. */
internal const val HTML_STILL_EDGE_PX = MediaPipeline.THUMBNAIL_MAX_EDGE_PX

/** A still is as wide as the page and at most two thirds as tall, which on a phone is no taller than a photo. */
internal const val HTML_STILL_ASPECT = 3f / 2f

/** A window that is closing may never draw again. */
private const val CAPTURE_TIMEOUT_MILLIS = 2_000L

/**
 * The pixel size of the still of a page shown [width] by [height], or null when nothing of it is on screen. The page's
 * own pixels are kept where they fit, so nothing is enlarged.
 */
internal fun htmlStillSize(
    width: Int,
    height: Int,
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val across = width.coerceAtMost(HTML_STILL_EDGE_PX)
    val full = (across / HTML_STILL_ASPECT).toLong()
    val shown = (across.toLong() * height / width).coerceAtMost(full).toInt()
    return across to shown.coerceAtLeast(1)
}

/**
 * Copies the top of the page in [page] from the reader's window, as the user sees it, into one picture of a bounded
 * size. The browser is never asked to draw a second time: outside its window it squeezes a page with margins. Null
 * when the page may have moved or left the screen. Call on the main thread.
 */
internal suspend fun captureHtmlStill(page: WebView): Bitmap? {
    val (width, height) = htmlStillSize(page.width, page.height) ?: return null
    val (vertical, horizontal) = page.isVerticalScrollBarEnabled to page.isHorizontalScrollBarEnabled
    val openingX = page.scrollX
    return try {
        // Scroll bars are not part of the page.
        page.isVerticalScrollBarEnabled = false
        page.isHorizontalScrollBarEnabled = false
        withTimeoutOrNull(CAPTURE_TIMEOUT_MILLIS) {
            awaitMediaViewerEntryFrame(page)
            if (page.showsItsTop(openingX)) page.copyTop(width, height)?.takeIf { page.showsItsTop(openingX) } else null
        }
    } finally {
        page.isVerticalScrollBarEnabled = vertical
        page.isHorizontalScrollBarEnabled = horizontal
    }
}

/** An untouched wide RTL page can start away from the left edge. Moving from its opening position ends the copy. */
private fun WebView.showsItsTop(openingX: Int): Boolean {
    val touched = (this as? HtmlPageBrowser)?.touched == true
    return isAttachedToWindow && scrollX == openingX && scrollY == 0 && !touched
}

/** Copies the first [height] of [width] parts of this view from its window, or gives null when that fails. */
private suspend fun View.copyTop(
    width: Int,
    height: Int,
): Bitmap? {
    val window = hostWindow() ?: return null
    val (left, top) = IntArray(2).also(::getLocationInWindow)
    val shown = Rect(left, top, left + this.width, top + this.width * height / width)
    return suspendCancellableCoroutine { waiting ->
        runCatching {
            // The page covers all of it, so the still needs no transparency and is stored as a smaller file.
            val still = createBitmap(width, height).apply { setHasAlpha(false) }
            val done = { result: Int ->
                if (waiting.isActive) waiting.resume(still.takeIf { result == PixelCopy.SUCCESS })
            }
            PixelCopy.request(window, shown, still, done, Handler(Looper.getMainLooper()))
        }.onFailure { if (waiting.isActive) waiting.resume(null) }
    }
}

/** The reader's own window. Never the chat's behind it, so a closing reader cannot give a picture of the chat. */
private fun View.hostWindow(): Window? {
    val hosts = generateSequence(parent) { it.parent }.filterIsInstance<DialogWindowProvider>()
    return hosts.firstOrNull()?.window
}
