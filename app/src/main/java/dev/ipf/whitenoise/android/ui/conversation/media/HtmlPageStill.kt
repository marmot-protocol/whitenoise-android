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
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleMaxWidth
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.abs

/** Longest edge of a page's still: the largest size the encrypted display thumbnails keep, so text stays sharp. */
internal const val HTML_STILL_EDGE_PX = MediaPipeline.THUMBNAIL_MAX_EDGE_PX

/** At the widest bubble, a still still fits within a photo's height, including after a window resize. */
internal val HTML_STILL_ASPECT = MessageBubbleMaxWidth.value / SINGLE_MEDIA_MAX_EXTENT_DP

/** A window that is closing may never draw again. */
private const val CAPTURE_TIMEOUT_MILLIS = 2_000L

/** The part of a still's width, one in this many, that text and pictures keep from its lower edge. */
private const val LOWER_MARGIN = 32

/** The part of a still's width, one in this many, that is its least height: room for a photo's download control. */
private const val LEAST_HEIGHT = 5

/** Two colours that differ by no more than this in red, green and blue count as the same. */
private const val SAME = 2
private const val COLOUR_MASK = 0xFF
private val COLOUR_SHIFTS = intArrayOf(0, 8, 16)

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
 * when the user touched the page, so that it may be moved, or when it left the screen. Call on the main thread.
 */
internal suspend fun captureHtmlStill(page: WebView): Bitmap? {
    val (width, height) = htmlStillSize(page.width, page.height) ?: return null
    val (vertical, horizontal) = page.isVerticalScrollBarEnabled to page.isHorizontalScrollBarEnabled
    return try {
        // Scroll bars are not part of the page.
        page.isVerticalScrollBarEnabled = false
        page.isHorizontalScrollBarEnabled = false
        withTimeoutOrNull(CAPTURE_TIMEOUT_MILLIS) {
            awaitMediaViewerEntryFrame(page)
            if (page.showsItsTop()) page.copyTop(width, height)?.takeIf { page.showsItsTop() } else null
        }
    } finally {
        page.isVerticalScrollBarEnabled = vertical
        page.isHorizontalScrollBarEnabled = horizontal
    }
}

/** False once the page may have moved, or left the reader, whose window then shows something else. */
private fun WebView.showsItsTop() = isAttachedToWindow && scrollY == 0 && (this as? HtmlPageBrowser)?.touched != true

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

/** True when every pixel has the same colour: the page drew nothing that a card could show. Call off main. */
internal fun Bitmap.isOneColour(): Boolean {
    val first = getPixel(0, 0)
    val row = IntArray(width)
    return (0 until height).all { y -> line(y, row).all { it == first } }
}

/**
 * This picture as a card shows it: up to the end of what is on the page, with a small margin in the page's own
 * background, so a short page leaves no empty band. A line of text or a picture that the lower edge cuts through or
 * almost touches is left out. A page without a gap near that edge stays as it is. Call off main.
 */
internal fun Bitmap.finished(): Bitmap {
    val margin = width / LOWER_MARGIN
    val top = height * 3 / 4
    val lower = List(height - top) { line(top + it) }
    val isPlain = { row: IntArray -> row.all { it == row[0] } }
    // With a card's borders, a sidebar or a gradient, no line has one colour. A gap there is one that comes back often.
    val comesBack = { row: IntArray -> lower.count(row::looksLike) > margin }
    val inner = height - 1 - margin downTo top
    val gap =
        inner.firstOrNull { isPlain(lower[it - top]) } ?: inner.firstOrNull { comesBack(lower[it - top]) }
            ?: return this
    val empty = lower[gap - top]
    // Each line is compared with the one below it, because a gradient from top to bottom changes on its way.
    var below = empty
    val last =
        (gap downTo 0).firstOrNull { y ->
            val above = line(y)
            !above.looksLike(below).also { below = above }
        } ?: return this
    val end = (last + 1 + margin).coerceAtLeast(width / LEAST_HEIGHT).coerceAtMost(height)
    for (y in gap until end) setPixels(empty, 0, width, 0, y, width, 1)
    return Bitmap.createBitmap(this, 0, 0, width, end)
}

/** Reads line [y] into [row]. */
private fun Bitmap.line(
    y: Int,
    row: IntArray = IntArray(width),
): IntArray = row.also { getPixels(it, 0, width, 0, y, width, 1) }

/** True when both lines look the same. The browser varies the colours of a gradient a little from line to line. */
private fun IntArray.looksLike(other: IntArray): Boolean =
    indices.all { x ->
        val one = this[x]
        val two = other[x]
        one == two || COLOUR_SHIFTS.all { abs((one shr it and COLOUR_MASK) - (two shr it and COLOUR_MASK)) <= SAME }
    }
