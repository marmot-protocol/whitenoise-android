package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A search result's tile tells a thumbnail that is loading from one that couldn't be loaded (#6179). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h640dp")
class GroupImageSearchTileTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The spinner shows only until the load fails; the result keeps its source and size and can still be chosen. */
    @Test
    fun aFailedThumbnailStopsTheSpinnerAndStaysSelectable() {
        val answer = CompletableDeferred<ImageBitmap?>()
        var taps = 0
        composeRule.setUiOtherContent {
            GroupImageSearchTile(result("a"), isSelected = false, { answer.await() }, { null }, onTap = { taps++ })
        }
        // An indeterminate spinner never lets the clock go idle, so step it by hand while it may show.
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()
        assertSpinners(1)

        answer.complete(null)
        repeat(3) { composeRule.mainClock.advanceTimeByFrame() }
        assertSpinners(0)
        composeRule.mainClock.autoAdvance = true
        composeRule.onNodeWithText("cdn.example", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("640x480", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithContentDescription("Result a").performClick()
        composeRule.runOnIdle { assertEquals(1, taps) }
    }

    /** A tile given another result after a failure loads that result's thumbnail. */
    @Test
    fun anotherResultLoadsAfterAFailure() {
        var name by mutableStateOf("a")
        val requested = mutableListOf<String>()
        composeRule.setUiOtherContent {
            GroupImageSearchTile(
                result(name),
                isSelected = false,
                imageLoader = { url ->
                    requested += url
                    null
                },
                imageCacheLookup = { null },
                onTap = {},
            )
        }
        composeRule.waitForIdle()
        name = "b"
        composeRule.waitForIdle()

        assertEquals(listOf("https://thumbs.example/a.jpg", "https://thumbs.example/b.jpg"), requested)
        assertSpinners(0)
    }

    /** At normal text size the source gets all the width the size leaves on their shared line. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theSourceFillsTheLineUpToTheSize() {
        composeRule.setUiOtherContent {
            Box(Modifier.width(100.dp)) {
                GroupImageSearchTile(result("a"), isSelected = false, { null }, { null }, onTap = {})
            }
        }
        val source = composeRule.onNodeWithText("cdn.example", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val size = composeRule.onNodeWithText("640x480", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals("both share one line", source.top, size.top)
        assertTrue("${size.left - source.right} unused beside the source", size.left - source.right <= 7.dp)
    }

    /** At the app's Large text size in RTL, the source and even a long size are complete and inside the tile. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeTextFooterIsReadable() = assertFooterReadable(AppFontScale.Large.factor, systemScale = 1f)

    /** The same holds at Extra large, the largest text size the app offers. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun extraLargeTextFooterIsReadable() = assertFooterReadable(AppFontScale.ExtraLarge.factor, systemScale = 1f)

    /** At twice the normal text size in RTL, the source and even a long size are complete and inside the tile. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeAppTextKeepsTheSourceAndSizeReadableInRtl() = assertFooterReadable(appScale = 2f, systemScale = 1f)

    /** The same holds when the system sets the text to 200%. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun largeSystemTextKeepsTheSourceAndSizeReadableInRtl() = assertFooterReadable(appScale = 1f, systemScale = 2f)

    /** Shows a common and a long size on tiles as wide as the sheet's and checks that no footer text is cut. */
    private fun assertFooterReadable(
        appScale: Float,
        systemScale: Float,
    ) {
        val sizes = listOf("640x480", "1920x1080")
        composeRule.setUiOtherContent(fontScale = appScale) {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(LocalDensity.current.density, systemScale),
            ) {
                Row {
                    sizes.forEach { size ->
                        Box(Modifier.width(100.dp).testTag(size)) {
                            GroupImageSearchTile(result(size, size), isSelected = false, { null }, { null }, onTap = {})
                        }
                    }
                }
            }
        }
        sizes.forEach { size ->
            val inTile = hasAnyAncestor(hasTestTag(size))
            val tile = composeRule.onNodeWithTag(size).fetchSemanticsNode().boundsInRoot
            listOf("cdn.example", size).forEach { text ->
                val node = composeRule.onNode(hasText(text) and inTile, useUnmergedTree = true)
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertFalse("$text is cut off", layout.hasVisualOverflow || layout.isLineEllipsized(0))
                val shown = node.fetchSemanticsNode()
                assertTrue("$text has no width", shown.size.width > 0)
                assertTrue("$text leaves the tile", shown.positionInRoot.x >= tile.left)
                assertTrue("$text leaves the tile", shown.positionInRoot.x + shown.size.width <= tile.right)
            }
        }
    }

    private fun assertSpinners(count: Int) {
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
            .assertCountEquals(count)
    }

    /** A result with its own thumbnail address, source and size. */
    private fun result(
        name: String,
        size: String = "640x480",
    ) = ImageSearchResult(
        imageUrl = "https://cdn.example/$name.jpg",
        thumbnailUrl = "https://thumbs.example/$name.jpg",
        sourceHost = "cdn.example",
        dimensionsLabel = size,
        title = "Result $name",
    )
}
