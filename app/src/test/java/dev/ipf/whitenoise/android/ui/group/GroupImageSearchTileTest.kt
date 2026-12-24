package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
        composeRule.onNodeWithText("640×480", useUnmergedTree = true).assertExists()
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

    private fun assertSpinners(count: Int) {
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
            .assertCountEquals(count)
    }

    /** A result with its own thumbnail address, source and size. */
    private fun result(name: String) =
        ImageSearchResult(
            imageUrl = "https://cdn.example/$name.jpg",
            thumbnailUrl = "https://thumbs.example/$name.jpg",
            sourceHost = "cdn.example",
            dimensionsLabel = "640×480",
            title = "Result $name",
        )
}
