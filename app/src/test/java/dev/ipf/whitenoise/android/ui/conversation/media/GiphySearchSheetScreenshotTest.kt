package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchResult
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

/** Captures the picker with mock provider results and proves selection forwards the chosen rendition. */
@Config(qualifiers = "w360dp-h650dp-mdpi")
class GiphySearchSheetScreenshotTest : ShotsComposeTest() {
    /** Results stay disabled until their own animation is ready, and failed previews cannot send. */
    @Test fun sendsOnlyAResultWithAPlayablePreview() {
        var selected: String? = null
        val secondPreview = mutableStateOf<GiphyPreviewState>(GiphyPreviewState.Loading)
        val playable = GiphyPreviewState.Playable(fixturePreview())
        render(
            GiphySearchState.Results(results),
            onSend = { selected = it.media.wireText() },
            preview = { if (it == results.first()) playable else secondPreview.value },
        )
        composeRule.onNodeWithContentDescription("Powered by GIPHY").assertIsDisplayed()
        composeRule
            .onNodeWithText(
                "GIPHY receives your search, language setting, and IP address. " +
                    "Recipients’ phones may automatically load GIFs from GIPHY, sharing their IP address.",
            ).assertIsDisplayed()
        val second = composeRule.onNodeWithText("Sleepy cat")
        second.assertIsNotEnabled().performTouchInput { click() }
        composeRule.runOnIdle { assertNull(selected) }
        composeRule.runOnIdle { secondPreview.value = GiphyPreviewState.Unavailable }
        second.assertIsNotEnabled().performTouchInput { click() }
        composeRule.runOnIdle { assertNull(selected) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_results_light.png")
        composeRule.onNodeWithContentDescription("Dancing cat").performClick()
        composeRule.runOnIdle { assertEquals(results.first().media.wireText(), selected) }
    }

    /** A failed search remains retryable at large font scale in RTL. */
    @Test
    @Config(qualifiers = "en-w320dp-h650dp-mdpi")
    fun showsRetryInDarkLargeRtl() {
        var retried = false
        render(GiphySearchState.Failed, darkRtl = true, onRetry = { retried = true })
        composeRule.onNodeWithText("Retry").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_retry_dark_rtl.png")
        composeRule.onNodeWithText("Retry").performClick()
        composeRule.runOnIdle { assertEquals(true, retried) }
    }

    /** Idle shows the opt-in Browse trending GIFs button, and tapping it invokes the trending callback. */
    @Test fun idleOffersOptInBrowseTrending() {
        var browsedTrending = false
        val field = TextFieldState("")
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Surface {
                    Column {
                        WhiteNoiseSheetHeader("Search GIFs", onClose = {})
                        GiphySearchContent(
                            searchField = field,
                            state = GiphySearchState.Idle,
                            onRetry = {},
                            onSend = {},
                            preview = { _, _ -> GiphyPreviewState.Loading },
                            onBrowseTrending = { browsedTrending = true },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("giphy.browse_trending").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_idle_light.png")
        composeRule.onNodeWithTag("giphy.browse_trending").performClick()
        composeRule.runOnIdle { assertEquals(true, browsedTrending) }
    }

    /** Paginated results show Load more and invoke the next-page callback on tap. */
    @Test fun paginatedResultsShowLoadMoreFooter() {
        var loadedMore = false
        val playable = GiphyPreviewState.Playable(fixturePreview())
        composeRule.setContent {
            ShotsTheme(darkTheme = false) {
                Surface {
                    Column {
                        WhiteNoiseSheetHeader("Search GIFs", onClose = {})
                        GiphySearchContent(
                            searchField = TextFieldState("cats"),
                            state = GiphySearchState.Results(results, hasMore = true),
                            onRetry = {},
                            onSend = {},
                            preview = { _, _ -> playable },
                            onLoadMore = { loadedMore = true },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("giphy.search.clear").assertIsDisplayed()
        composeRule.onNodeWithTag("giphy.load_more").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_load_more_light.png")
        composeRule.onNodeWithTag("giphy.load_more").performClick()
        composeRule.runOnIdle { assertEquals(true, loadedMore) }
    }

    /** Idle keeps the opt-in Browse trending GIFs button readable in dark RTL at large font scale. */
    @Test
    @Config(qualifiers = "en-w320dp-h650dp-mdpi")
    fun idleShowsBrowseTrendingInDarkLargeRtl() {
        render(GiphySearchState.Idle, darkRtl = true, fieldText = "")
        composeRule.onNodeWithTag("giphy.browse_trending").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_idle_dark_rtl.png")
    }

    /** The loading-more footer shows a progress indicator under the existing results. */
    @Test fun loadingMoreFooterShowsProgress() {
        render(GiphySearchState.Results(results, hasMore = true, loadingMore = true), playable = true)
        composeRule.onNodeWithTag("giphy.load_more").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_loading_more_light.png")
    }

    /** A failed next page offers Retry in the footer, which re-requests the page. */
    @Test fun failedLoadMoreFooterOffersRetry() {
        var loadedMore = false
        render(
            GiphySearchState.Results(results, hasMore = true, loadMoreFailed = true),
            playable = true,
            onLoadMore = { loadedMore = true },
        )
        composeRule.onNodeWithTag("giphy.load_more.retry").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_load_more_failed_light.png")
        composeRule.onNodeWithTag("giphy.load_more.retry").performClick()
        composeRule.runOnIdle { assertEquals(true, loadedMore) }
    }

    /** A failed next page stays retryable at large font scale in dark RTL. */
    @Test
    @Config(qualifiers = "en-w320dp-h650dp-mdpi")
    fun failedLoadMoreFooterInDarkLargeRtl() {
        render(
            GiphySearchState.Results(results, hasMore = true, loadMoreFailed = true),
            darkRtl = true,
            playable = true,
        )
        composeRule.onNodeWithTag("giphy.load_more.retry").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/giphy_search_load_more_failed_dark_rtl.png")
    }

    /** Renders the sheet content for [state], optionally with playable previews and a pagination callback. */
    private fun render(
        state: GiphySearchState,
        darkRtl: Boolean = false,
        fieldText: String = "cats",
        playable: Boolean = false,
        onLoadMore: () -> Unit = {},
        onRetry: () -> Unit = {},
        onSend: (GiphySearchResult) -> Unit = {},
        preview: (GiphySearchResult) -> GiphyPreviewState = { GiphyPreviewState.Loading },
    ) {
        val field = TextFieldState(fieldText)
        val direction = if (darkRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
        composeRule.setContent {
            ShotsTheme(
                darkTheme = darkRtl,
                fontScale = if (darkRtl) 1.6f else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface {
                    Column {
                        WhiteNoiseSheetHeader("Search GIFs", onClose = {})
                        GiphySearchContent(
                            field,
                            state,
                            onRetry,
                            onSend,
                            preview = { item, _ ->
                                if (playable) GiphyPreviewState.Playable(fixturePreview()) else preview(item)
                            },
                            onLoadMore = onLoadMore,
                        )
                    }
                }
            }
        }
    }

    /** Deterministic raster frames let goldens exercise the same playable content as the real picker. */
    private fun fixturePreview(): GiphyPreview =
        GiphyPreview(
            listOf(42f, 56f).map { pupilX ->
                val bitmap = Bitmap.createBitmap(160, 128, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                canvas.drawColor(Color.rgb(226, 211, 249))
                paint.color = Color.rgb(247, 173, 103)
                canvas.drawOval(28f, 43f, 132f, 119f, paint)
                canvas.drawCircle(50f, 49f, 20f, paint)
                canvas.drawCircle(110f, 49f, 20f, paint)
                paint.color = Color.rgb(67, 44, 50)
                canvas.drawCircle(pupilX + 12f, 78f, 5f, paint)
                canvas.drawCircle(pupilX + 50f, 78f, 5f, paint)
                canvas.drawOval(75f, 89f, 85f, 96f, paint)
                GiphyPreviewFrame(bitmap.asImageBitmap(), durationMs = 60_000L)
            },
        )

    private val results =
        listOf("Dancing cat", "Sleepy cat").mapIndexed { index, title ->
            val media = RemoteGiphyMedia("https://media.giphy.com/media/cat$index/giphy.gif", "Cats")
            GiphySearchResult(title, media)
        }
}
