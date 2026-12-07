package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageSearchClient
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.ui.group.ImageSearchSheet
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Covers the inline search spinner against the real image picker sheet. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupImageSearchLoadingScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** A pending search shows the inline progress indicator. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun pendingSearchShowsProgress() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pendingSearch =
            object : ImageSearchClient {
                override suspend fun search(query: String): List<ImageSearchResult> = awaitCancellation()
            }
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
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
    }
}
