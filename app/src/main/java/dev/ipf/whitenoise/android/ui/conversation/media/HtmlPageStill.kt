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
import kotlin.math.abs

/** Longest edge of a page's still: the largest size the encrypted display thumbnails keep, so text stays sharp. */
internal const val HTML_STILL_EDGE_PX = MediaPipeline.THUMBNAIL_MAX_EDGE_PX

/** A still is as wide as the page and at most two thirds as tall, which on a phone is no taller than a photo. */
internal const val HTML_STILL_ASPECT = 3f / 2f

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

/** True when every pixel has the same colour: the page drew nothing that a card could show. Call off main. */
internal fun Bitmap.isOneColour(): Boolean {
    val first = getPixel(0, 0)
    val row = IntArray(width)
    return (0 until height).all { y -> line(y, row).all { it == first } }
}

/**
 * This picture as a card shows it: up to the end of what is on the page, with a small margin in the page's own
 * background. A line of text or a picture that the lower edge cuts through or almost touches is left out when there
 * is a gap above it. A page without a clear gap, including an unbroken band of colour, stays as it is. Call off main.
 */
internal fun Bitmap.finished(): Bitmap {
    val margin = stillMargin
    val gap = lowestGap(rows = height, spare = margin) ?: return this
    val empty = line(gap)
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

/**
 * The lowest line between two parts of the page in the last quarter of the first [rows] lines, at least [spare] lines
 * above their end. Null when there is none. Call off main.
 */
internal fun Bitmap.lowestGap(
    rows: Int,
    spare: Int = 0,
): Int? {
    val top = rows * 3 / 4
    val lower = List(rows - top) { line(top + it) }
    val inner = rows - 1 - spare downTo top
    val plain =
        inner.firstOrNull { y ->
            val row = lower[y - top]
            row.all { it == row[0] }
        }
    if (plain != null) return plain.takeUnless { startsBand(it, repeatedRows = false) }
    // With a card's borders, a sidebar or a gradient, a gap is a line that comes back often.
    return inner
        .firstOrNull { y -> lower.count(lower[y - top]::looksLike) > stillMargin }
        ?.takeUnless { startsBand(it, repeatedRows = true) }
}

/** Adjacent bands without a returning background may be an image, so keep the full still. */
private fun Bitmap.startsBand(
    gap: Int,
    repeatedRows: Boolean,
): Boolean {
    val ground = line(gap)
    var below = ground.copyOf()
    var scratch = IntArray(width)
    for (y in gap - 1 downTo 0) {
        val above = line(y, scratch)
        if (!above.looksLike(below)) {
            val plainBand = !repeatedRows && above.all { it == above[0] }

            // Look past a thin divider for repeated rows only at a change across most of the page.
            var previous = above
            var next = below
            val nearby = y - 1 downTo (y - stillMargin).coerceAtLeast(0)
            val priorBand =
                when {
                    plainBand -> true
                    above.looksLike(below, allowedDifferences = width / 2) -> false
                    else ->
                        nearby.any {
                            val matches = line(it, next).looksLike(previous)
                            val used = previous
                            previous = next
                            next = used
                            matches
                        }
                }
            return priorBand && (0 until y).none { line(it, scratch).looksLike(ground) }
        }
        scratch = below
        below = above
    }
    // The candidate row belongs to the opening band. There is no content above it for a crop to preserve.
    return true
}

/** The lines that text and pictures keep from a still's lower edge. */
internal val Bitmap.stillMargin get() = width / LOWER_MARGIN

/** Reads line [y] into [row]. */
private fun Bitmap.line(
    y: Int,
    row: IntArray = IntArray(width),
): IntArray = row.also { getPixels(it, 0, width, 0, y, width, 1) }

/** Compares lines with room for small gradient variations and up to [allowedDifferences] changed pixels. */
private fun IntArray.looksLike(
    other: IntArray,
    allowedDifferences: Int = 0,
): Boolean {
    var differences = 0
    for (x in indices) {
        val one = this[x]
        val two = other[x]
        if (one == two) continue
        val different = COLOUR_SHIFTS.any { abs((one shr it and COLOUR_MASK) - (two shr it and COLOUR_MASK)) > SAME }
        if (different) {
            differences++
            if (differences > allowedDifferences) return false
        }
    }
    return true
}
