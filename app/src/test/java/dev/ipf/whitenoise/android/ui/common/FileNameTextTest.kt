package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The pixels of file names that do not fit, which show what is left of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FileNameTextTest {
    @get:Rule val compose = createComposeRule()

    private val style = TextStyle(fontSize = 16.sp, textDirection = TextDirection.Content)

    /** A long Hebrew name keeps its extension in both layout directions. */
    @Test fun aLongHebrewNameKeepsItsExtension() = assertKeepsExtension(HEBREW.repeat(4))

    /** So does an Arabic one. */
    @Test fun aLongArabicNameKeepsItsExtension() = assertKeepsExtension(ARABIC.repeat(4))

    /** A name that fits is laid out as one text. */
    @Test
    fun aRightToLeftNameThatFitsLooksLikeAnyText() {
        compose.setContent {
            Column {
                Sample("name", LayoutDirection.Ltr, 300.dp) { FileNameText("$HEBREW.html", style, Color.Black, it) }
                Sample("text", LayoutDirection.Ltr, 300.dp) { Text("$HEBREW.html", it, Color.Black, style = style) }
            }
        }
        assertEquals(ink("text"), ink("name"))
        assertEquals(columns("text"), columns("name"))
    }

    /** Checks the drawn end of [name] in both layout directions, and that it is read as a whole. */
    private fun assertKeepsExtension(name: String) {
        compose.setContent {
            Column {
                for (direction in LayoutDirection.entries) {
                    Sample("$direction", direction, 160.dp) { FileNameText("$name.html", style, Color.Black, it) }
                }
                Text(
                    ".html",
                    Modifier.background(Color.White).testTag("extension"),
                    Color.Black,
                    style = style.copy(textDirection = TextDirection.Rtl),
                )
            }
        }
        val extension = ink("extension")
        val width = columns("extension").last + 1
        for (direction in LayoutDirection.entries) {
            assertEquals("the extension ends the name in $direction", extension, ink("$direction", until = width))
            assertTrue("the name itself starts at the right edge in $direction", columns("$direction").last > 150)
            compose.onNodeWithTag("$direction").assertTextEquals("$name.html")
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Sample(
        tag: String,
        direction: LayoutDirection,
        width: Dp,
        content: @Composable (Modifier) -> Unit,
    ) = CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Box(Modifier.width(width).background(Color.White)) { content(Modifier.fillMaxWidth().testTag(tag)) }
    }

    /** Every pixel left of [until] that the text on [tag] draws, counted from its highest one. */
    private fun ink(
        tag: String,
        until: Int = Int.MAX_VALUE,
    ): Map<Pair<Int, Int>, Color> {
        val drawn = drawn(tag).filterKeys { (x, _) -> x < until }
        val top = drawn.keys.minOf { (_, y) -> y }
        return drawn.mapKeys { (place, _) -> place.first to place.second - top }
    }

    /** The first and last column that the text on [tag] draws in. */
    private fun columns(tag: String) = drawn(tag).keys.map { (x, _) -> x }.let { it.min()..it.max() }

    private fun drawn(tag: String): Map<Pair<Int, Int>, Color> {
        val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
        val places = (0 until pixels.height).flatMap { y -> (0 until pixels.width).map { x -> x to y } }
        return places.associateWith { (x, y) -> pixels[x, y] }.filterValues { it != Color.White }
    }

    private companion object {
        /** "Garden plan" and "report", without an extension. */
        const val HEBREW = "\u05EA\u05D5\u05DB\u05E0\u05D9\u05EA \u05D4\u05D2\u05D9\u05E0\u05D4"
        const val ARABIC = "\u062A\u0642\u0631\u064A\u0631 "
    }
}
