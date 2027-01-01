package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import kotlin.math.abs

/** The part of a still's width, one in this many, that text and pictures keep from its lower edge. */
private const val LOWER_MARGIN = 32

/** The part of a still's width, one in this many, that is its least height: room for a photo's download control. */
private const val LEAST_HEIGHT = 5

/** Two colours that differ by no more than this in red, green and blue count as the same. */
private const val SAME = 2
private const val COLOUR_MASK = 0xFF
private val COLOUR_SHIFTS = intArrayOf(0, 8, 16)

/** True when every pixel has the same colour: the page drew nothing that a card could show. Call off main. */
internal fun Bitmap.isOneColour(): Boolean {
    val first = getPixel(0, 0)
    val row = IntArray(width)
    return (0 until height).all { y -> line(y, row).all { it == first } }
}

/**
 * This picture as a card shows it: up to the end of what is on the page, with a small margin in the page's own
 * background. A line of text or a picture that the lower edge cuts through or almost touches is left out when there
 * is a gap above it. Unbroken bands of colour and gentle gradients can obscure gaps and keep the full height.
 * Call off main.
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

            // Look past a thin divider for repeated rows. A gradient that resumes beneath a block is background.
            var previous = above
            var next = below
            val nearby = y - 1 downTo (y - stillMargin).coerceAtLeast(0)
            val priorBand =
                when {
                    gradientResumesBelow(above, below, ground) -> false
                    plainBand -> true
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

/** A margin's gradient continues through the change and extends across the row below it. */
private fun gradientResumesBelow(
    above: IntArray,
    below: IntArray,
    ground: IntArray,
): Boolean {
    val firstChange = above.indices.first { !above[it].looksLike(below[it]) }
    val lastChange = above.indices.last { !above[it].looksLike(below[it]) }
    val left = firstChange - 1
    val right = lastChange + 1
    val continuesOnLeft =
        left >= 0 &&
            !ground[left].looksLike(below[left]) &&
            below[left].looksLike(below[firstChange]) &&
            ground[left].looksLike(ground[firstChange])
    val continuesOnRight =
        right < above.size &&
            !ground[right].looksLike(below[right]) &&
            below[right].looksLike(below[lastChange]) &&
            ground[right].looksLike(ground[lastChange])
    // Compare the band both at the change and at the gap. A chart can match the margin on just one row.
    return (continuesOnLeft || continuesOnRight) &&
        (firstChange until lastChange).all { x ->
            below[x].looksLike(below[x + 1]) && ground[x].looksLike(ground[x + 1])
        }
}

/** The lines that text and pictures keep from a still's lower edge. */
internal val Bitmap.stillMargin get() = width / LOWER_MARGIN

/** Reads line [y] into [row]. */
private fun Bitmap.line(
    y: Int,
    row: IntArray = IntArray(width),
): IntArray = row.also { getPixels(it, 0, width, 0, y, width, 1) }

/** Compares lines with room for small gradient variations. */
private fun IntArray.looksLike(other: IntArray): Boolean = indices.all { this[it].looksLike(other[it]) }

/** Small changes in any channel can occur between adjacent lines of a gradient. */
private fun Int.looksLike(other: Int): Boolean =
    this == other || COLOUR_SHIFTS.all { abs((this shr it and COLOUR_MASK) - (other shr it and COLOUR_MASK)) <= SAME }
