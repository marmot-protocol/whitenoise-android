package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageSearchClient
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.ui.group.GroupImageSearchTile
import dev.ipf.whitenoise.android.ui.group.ImageSearchSheet
import kotlinx.coroutines.awaitCancellation
import org.junit.Test
import org.robolectric.annotation.Config

/** Covers the inline search spinner in the real image picker sheet and results whose thumbnail failed. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupImageSearchLoadingScreenshotTest : ShotsComposeTest() {
    /** Keep a search in progress while capturing the result-loading state at 200% in RTL. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun pendingSearchShowsProgress() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pendingSearch =
            object : ImageSearchClient {
                override suspend fun search(query: String): List<ImageSearchResult> = awaitCancellation()
            }
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = 2f, rtl = true) {
                ImageSearchSheet(
                    initialUrl = "",
                    header = context.getString(R.string.group_image_search_title),
                    title = "Book group",
                    seed = "book-group",
                    urlLabel = context.getString(R.string.group_avatar_url),
                    applyInFlight = false,
                    onApply = {},
                    onDismiss = {},
                    searchClient = pendingSearch,
                )
            }
        }
        val queryLabel = context.getString(R.string.group_image_search_query_label)
        composeRule
            .onNode(hasText(queryLabel) and hasSetTextAction())
            .performScrollTo()
            .performTextReplacement("Library")
        composeRule.onNodeWithContentDescription(context.getString(R.string.group_image_search_action)).performClick()
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeBy(192L)
        composeRule
            .onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("sheet.surface")
            .captureRoboImage("src/test/snapshots/group_image_search_loading_amoled_large_rtl.png")
    }

    /** Results without a loadable thumbnail beside one that loaded, in the light theme. */
    @Test
    fun failedThumbnailsLight() = failedThumbnails("light", darkTheme = false)

    /** Results without a loadable thumbnail beside one that loaded, in the dark theme. */
    @Test
    fun failedThumbnailsDark() = failedThumbnails("dark", darkTheme = true)

    /** At 200% in RTL the source and the size each have their own line, below the picture icon. */
    @Test
    fun failedThumbnailsAmoledLargeRtl() {
        failedThumbnails("amoled_large_rtl", darkTheme = true, amoled = true, fontScale = 2f, rtl = true)
    }

    /** Captures a failed, a selected failed and a loaded result side by side at the sheet's tile size. */
    private fun failedThumbnails(
        name: String,
        darkTheme: Boolean,
        amoled: Boolean = false,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val cyan = Paint().apply { color = Color.Cyan }
        val loaded = ImageBitmap(8, 8).also { Canvas(it).drawRect(0f, 0f, 8f, 8f, cyan) }
        composeRule.setContent {
            ShotsTheme(darkTheme = darkTheme, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                Surface(Modifier.testTag("tiles")) {
                    Row(Modifier.width(336.dp).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("failed", "selected", "loaded").forEach { result ->
                            Box(Modifier.weight(1f)) {
                                GroupImageSearchTile(
                                    ImageSearchResult(result, null, "cdn.example", "640x480", result),
                                    isSelected = result == "selected",
                                    imageLoader = { null },
                                    imageCacheLookup = { url -> loaded.takeIf { url == "loaded" } },
                                    onTap = {},
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("tiles").captureRoboImage("src/test/snapshots/group_image_search_failed_$name.png")
    }
}
