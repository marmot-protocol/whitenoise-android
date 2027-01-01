package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The picture taken of an opened page: its size, and when there is none. The device test covers what it shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlPageStillTest {
    /** A still keeps the page's own pixels, and a large screen or a long page needs no more than a bounded size. */
    @Test
    fun theSizeIsThePagesOwnUpToABound() {
        assertEquals("sharp at the width of a bubble", 1080 to 720, htmlStillSize(1080, 2000))
        assertEquals(1280 to 853, htmlStillSize(4000, 30_000))
        assertEquals("a reader wider than tall shows less", 1000 to 500, htmlStillSize(1000, 500))
        assertEquals(1280 to 1, htmlStillSize(4000, 1))
        assertNull(htmlStillSize(0, 800))
        assertNull(htmlStillSize(800, 0))
    }

    /** A page that is not on screen gives no still, and the reader keeps its scroll bars. */
    @Test
    fun aPageWithoutAWindowGivesNoStill() =
        runBlocking {
            val page = WebView(ApplicationProvider.getApplicationContext<Context>())
            assertNull(captureHtmlStill(page))
            page.right = 400
            page.bottom = 800
            page.isHorizontalScrollBarEnabled = false

            assertNull(captureHtmlStill(page))
            assertTrue(page.isVerticalScrollBarEnabled)
            assertFalse(page.isHorizontalScrollBarEnabled)
        }

    /** One pixel of another colour is enough for a page to count as drawn. */
    @Test
    fun onlyAPageOfOneColourCountsAsBlank() {
        val still = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        still.eraseColor(Color.WHITE)
        assertTrue(still.isOneColour())
        still.setPixel(39, 29, Color.BLACK)
        assertFalse(still.isOneColour())
    }

    /** A line of text cut by the lower edge is left out in the page's own colour, and whole lines stay. */
    @Test
    fun aLineCutByTheLowerEdgeIsLeftOut() {
        val page = blue(30)
        page.setPixel(5, 24, Color.WHITE)
        (27..29).forEach { page.setPixel(5, it, Color.WHITE) }

        val still = page.finished()

        assertEquals("a margin below the whole line", 26, still.height)
        assertEquals("the whole line stays", Color.WHITE, still.getPixel(5, 24))
        assertEquals(Color.BLUE, still.getPixel(5, 25))
    }

    /** A line that ends right at the lower edge is whole, but looks cut, so it is left out too. */
    @Test
    fun aLineThatTouchesTheLowerEdgeIsLeftOut() {
        val page = blue(48)
        page.setPixel(5, 40, Color.WHITE)
        page.setPixel(5, 47, Color.WHITE)

        assertEquals("only the line above stays", 42, page.finished().height)
    }

    /** A page shorter than the still ends where its last line or picture does, so no empty band is left below it. */
    @Test
    fun aShortPageEndsWithItsContent() {
        val page = blue(30)
        page.setPixel(5, 12, Color.WHITE)
        assertEquals(40 to 14, page.finished().run { width to height })

        val line = blue(30)
        line.setPixel(5, 1, Color.WHITE)
        assertEquals("a photo's download control still fits", 8, line.finished().height)
        assertEquals("a reader wider than tall shows less", 5, blue(5).also { it.setPixel(5, 1, 0) }.finished().height)
    }

    /** A page that goes on past the lower edge without a gap, or shows its first line only there, is not changed. */
    @Test
    fun aPageWithoutAGapStaysAsItIs() {
        val still = blue(30)
        (15..29).forEach { still.setPixel(it, it, Color.WHITE) }
        assertSame(still, still.finished())

        val late = blue(30)
        (27..29).forEach { late.setPixel(5, it, Color.WHITE) }
        assertSame(late, late.finished())
        assertEquals(Color.WHITE, late.getPixel(5, 29))
    }

    /** Gaps count too where no line has one colour: in a card with borders, beside a sidebar and on a gradient. */
    @Test
    fun aGapIsFoundWhateverThePageStandsOn() {
        for ((name, ground) in GROUNDS) {
            val long = page(ground, lines = 40).finished()
            val end = TOP + 17 * STEP + LINE
            assertEquals("$name: whole lines and a margin", end + 33, long.height)
            assertEquals("$name: the last whole line stays", Color.BLACK, long.getPixel(TEXT, end - 1))
            for (y in end until long.height) {
                assertTrue("$name: only the page below it", (0 until WIDE).all { long.getPixel(it, y) == ground(it) })
            }
            val short = page(ground, lines = 6).finished()
            assertEquals("$name: no empty band", TOP + 5 * STEP + LINE + 33, short.height)
        }
    }

    /** A box that the lower edge cuts through is left out where the page itself has a gap above it. */
    @Test
    fun aBoxCutByTheLowerEdgeIsLeftOut() {
        val page = page({ Color.WHITE }, lines = 15)
        for (y in 600 until page.height) (100..900).forEach { page.setPixel(it, y, Color.GRAY) }

        assertEquals(TOP + 14 * STEP + LINE + 33, page.finished().height)
    }

    /** A gradient from top to bottom has another colour on each line, which is not content either. */
    @Test
    fun aGradientFromTopToBottomLeavesNoEmptyBand() {
        val page = page({ Color.WHITE }, lines = 6)
        for (y in 0 until page.height) {
            for (x in 0 until WIDE) if (page.getPixel(x, y) == Color.WHITE) page.setPixel(x, y, shade(y))
        }

        val still = page.finished()

        assertEquals(TOP + 5 * STEP + LINE + 33, still.height)
        val lastLine = still.height - 1
        assertEquals("the margin has the page's own colours", shade(lastLine), still.getPixel(0, lastLine))
    }

    /** A block of one colour is content, although each of its lines looks like a line of an empty page. */
    @Test
    fun aBlockOfOneColourStaysOnThePage() {
        val page = blue(60)
        for (y in 20..39) (0 until 40).forEach { page.setPixel(it, y, Color.RED) }

        val still = page.finished()

        assertEquals(41, still.height)
        assertEquals(Color.RED, still.getPixel(0, 39))
    }

    /** A full-width chart with no gap keeps all its visible bands, including when a wide card shows fewer rows. */
    @Test
    fun aGaplessChartKeepsItsVisibleBands() {
        val chart = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
        for (y in 0 until chart.height) {
            val colour =
                when {
                    y < 200 -> Color.BLUE
                    y < 330 -> Color.RED
                    else -> Color.GREEN
                }
            chart.setPixels(IntArray(chart.width) { colour }, 0, chart.width, 0, y, chart.width, 1)
        }

        assertSame(chart, chart.finished())
        assertNull(chart.lowestGap(rows = 350))
    }

    /** A border creates repeating rows around each chart band without adding any background between bands. */
    @Test
    fun aBorderedChartKeepsItsVisibleBands() {
        assertKeepsBorderedBands(middleStarts = 200, divider = false)
        assertKeepsBorderedBands(middleStarts = 200, divider = true)
        assertKeepsBorderedBands(middleStarts = 320, divider = false)
        assertKeepsBorderedBands(middleStarts = 200, divider = false, panelStarts = 321)
    }

    /** Tests both full capture and wide-card cropping for a bordered chart with no returning background. */
    private fun assertKeepsBorderedBands(
        middleStarts: Int,
        divider: Boolean,
        panelStarts: Int = 767,
    ) {
        val chart = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
        val bands =
            listOf(
                0 until middleStarts to Color.BLUE,
                middleStarts until 330 to Color.RED,
                330 until 512 to Color.GREEN,
            )
        for ((band, colour) in bands) {
            val row =
                IntArray(chart.width) { x ->
                    if (x == 0 || x >= panelStarts) Color.BLACK else colour
                }
            for (y in band) chart.setPixels(row, 0, chart.width, 0, y, chart.width, 1)
        }
        if (divider) chart.setPixels(IntArray(chart.width) { Color.BLACK }, 0, chart.width, 0, 329, chart.width, 1)

        assertSame(chart, chart.finished())
        assertNull(chart.lowestGap(rows = 350))
    }

    /** A banner ends where the page's gradient resumes, even when it touches one edge. */
    @Test
    fun aBannerOnAGradientLeavesNoEmptyBand() {
        for (columns in listOf(40..727, 0..299, 468..767)) {
            val page = pageOnGradient(columns) { y -> Color.RED.takeIf { y in 180..189 } }
            val still = page.finished()

            assertEquals("columns $columns", 214, still.height)
            assertEquals(Color.RED, still.getPixel(columns.first, 189))
            assertEquals(page.getPixel(columns.first, 213), still.getPixel(columns.first, 213))
        }
    }

    /** A gradient beside the chart cannot identify the contents of the chart column. */
    @Test
    fun aChartOnAGradientKeepsItsVisibleBands() {
        val chart =
            pageOnGradient(40..727) { y ->
                when {
                    y < 200 -> Color.BLUE
                    y < 330 -> Color.RED
                    else -> Color.GREEN
                }
            }

        assertSame(chart, chart.finished())
        assertNull(chart.lowestGap(rows = 350))
    }

    /** A neighbouring chart column can match the new band even though the gradient is farther away. */
    @Test
    fun aSteppedChartOnAGradientKeepsItsVisibleBands() {
        for (reflected in listOf(false, true)) {
            val chartColumns = if (reflected) 40..767 else 0..727
            val stepColumns = if (reflected) 40..383 else 384..727
            val chart = pageOnGradient(chartColumns) { y -> if (y < 330) Color.BLUE else Color.RED }
            for (y in 200 until 330) {
                for (x in stepColumns) chart.setPixel(x, y, Color.RED)
            }

            assertSame("reflected=$reflected", chart, chart.finished())
        }
    }

    /** Text and blocks on a short page leave a small margin even when the background changes in both directions. */
    @Test
    fun aShortPageOnADiagonalGradientLeavesNoEmptyBand() {
        for (columns in listOf(40..727, 0..299, 468..767)) {
            val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
            for (y in 0 until page.height) {
                val row =
                    IntArray(page.width) { x ->
                        val step = x / 3 + y / 4
                        if (x in columns && y in 180..189) {
                            Color.RED
                        } else {
                            Color.rgb(102 + step / 20, 126 - step / 7, 234 - step / 7)
                        }
                    }
                page.setPixels(row, 0, page.width, 0, y, page.width, 1)
            }

            val still = page.finished()
            assertEquals("columns $columns", 214, still.height)
            assertEquals(Color.RED, still.getPixel(columns.first, 189))
            assertEquals(page.getPixel(columns.first, 213), still.getPixel(columns.first, 213))
        }
    }

    /** A chart may match the margin on one row and diverge from it below. */
    @Test
    fun aChartBandThatBrieflyMatchesTheMarginStaysVisible() {
        val bandStart = 330
        val shade = 240 - bandStart / 8
        val matchingColour = Color.rgb(shade, shade, shade)
        for (columns in listOf(40..727, 0..727, 40..767)) {
            val chart = pageOnGradient(columns) { y -> if (y < bandStart) Color.BLUE else matchingColour }

            assertSame("columns $columns", chart, chart.finished())
        }
    }

    /** A gentle gradient can make an apparent gap too ambiguous for a safe crop. */
    @Test
    fun aGentleGradientCanKeepTheFullStill() {
        val page = page({ Color.WHITE }, lines = 40)
        for (y in 0 until page.height) {
            val shade = 240 - y / 8
            for (x in 0 until page.width) {
                if (page.getPixel(x, y) == Color.WHITE) page.setPixel(x, y, Color.rgb(shade, shade, shade))
            }
        }

        assertSame(page, page.finished())
    }

    /** A vertical gradient continues around content that paints its own column. */
    private fun pageOnGradient(
        columns: IntRange,
        content: (Int) -> Int?,
    ): Bitmap {
        val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
        for (y in 0 until page.height) {
            val shade = 240 - y / 8
            val ground = Color.rgb(shade, shade, shade)
            val colour = content(y) ?: ground
            val row = IntArray(page.width) { x -> if (x in columns) colour else ground }
            page.setPixels(row, 0, page.width, 0, y, page.width, 1)
        }
        return page
    }

    /** A flat panel can be empty space or the last band of a narrow chart. */
    @Test
    fun aTopAlignedTileOnAFlatPageKeepsTheFullStill() {
        val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val row = IntArray(300) { Color.RED }
        for (y in 0..189) page.setPixels(row, 0, row.size, 0, y, row.size, 1)

        assertSame(page, page.finished())
    }

    /** A flat background touching a two-tone header can be a third chart band, with or without borders. */
    @Test
    fun aHeaderThatLooksLikeAChartKeepsTheFullStill() {
        for (bordered in listOf(false, true)) {
            val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888)
            for (y in 0 until page.height) {
                val colour =
                    when {
                        y < 75 -> Color.BLUE
                        y < 150 -> Color.RED
                        else -> Color.WHITE
                    }
                val row = IntArray(page.width) { x -> if (bordered && (x == 0 || x == 767)) Color.BLACK else colour }
                page.setPixels(row, 0, page.width, 0, y, page.width, 1)
            }

            assertSame(page, page.finished())
        }
    }

    /** A block with the page's background on either end trims even near the bottom of the still. */
    @Test
    fun aSolidBlockLeavesNoEmptyBand() {
        val page = Bitmap.createBitmap(768, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val block = IntArray(page.width) { Color.RED }
        for (y in 20 until 420) page.setPixels(block, 0, page.width, 0, y, page.width, 1)

        val bordered = page.copy(Bitmap.Config.ARGB_8888, true)
        for (y in 0 until bordered.height) {
            bordered.setPixel(0, y, Color.BLACK)
            bordered.setPixel(bordered.width - 1, y, Color.BLACK)
        }

        for (fixture in listOf(page, bordered)) {
            val still = fixture.finished()
            assertEquals(444, still.height)
            assertEquals(Color.RED, still.getPixel(1, 419))
            assertEquals(Color.WHITE, still.getPixel(1, 443))
        }
    }

    /** The colour of line [y] of a page that gets darker from top to bottom. */
    private fun shade(y: Int) = Color.rgb(250 - y / 4, 250 - y / 4, 250 - y / 8)

    /** The browser varies a gradient's colours from line to line, which is not content. */
    @Test
    fun aGradientMayVaryALittle() {
        val page = page(GROUNDS.getValue("gradient"), lines = 6)
        for (y in 0 until page.height) {
            val x = 600 + y * 7 % 400
            page.setPixel(x, y, page.getPixel(x, y) + 1)
        }

        assertEquals(TOP + 5 * STEP + LINE + 33, page.finished().height)
    }

    /** A page as wide as a phone on [ground], with [lines] of text of which no two look the same. */
    private fun page(
        ground: (Int) -> Int,
        lines: Int,
    ): Bitmap {
        val page = Bitmap.createBitmap(WIDE, 720, Bitmap.Config.ARGB_8888)
        val row = IntArray(WIDE, ground)
        for (y in 0 until page.height) page.setPixels(row, 0, WIDE, 0, y, WIDE, 1)
        for (y in TOP until minOf(page.height, TOP + lines * STEP)) {
            val (line, part) = (y - TOP) / STEP to (y - TOP) % STEP
            if (part < LINE) (TEXT..TEXT + 100 + line * 7 + part * 5).forEach { page.setPixel(it, y, Color.BLACK) }
        }
        return page
    }

    /** A page 40 wide in one colour. */
    private fun blue(height: Int): Bitmap {
        val page = Bitmap.createBitmap(40, height, Bitmap.Config.ARGB_8888)
        return page.apply { eraseColor(Color.BLUE) }
    }

    private companion object {
        const val WIDE = 1080
        const val TEXT = 300

        /** Where the first line of text starts, how far the lines are apart, and how high each one is. */
        const val TOP = 30
        const val STEP = 36
        const val LINE = 22

        /** What a page stands on, from left to right. No line of it has one colour. */
        val GROUNDS =
            mapOf<String, (Int) -> Int>(
                "bordered card" to { x -> if (x < 40 || x >= WIDE - 40) Color.LTGRAY else Color.WHITE },
                "sidebar" to { x -> if (x < 250) Color.DKGRAY else Color.WHITE },
                "gradient" to { x -> Color.rgb(200, 220, 100 + x / 10) },
            )
    }
}
