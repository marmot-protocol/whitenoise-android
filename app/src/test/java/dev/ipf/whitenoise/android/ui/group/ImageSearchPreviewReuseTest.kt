@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import dev.ipf.whitenoise.android.media.ImageSearchClient
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h640dp")
class ImageSearchPreviewReuseTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Verifies preview display resolution reuses hit thumbnails while preserving fallback and pasted URLs. */
    @Test
    fun previewDisplayUrlPrefersSearchHitThumbnailAndPreservesFallbacks() {
        val hits =
            listOf(
                ImageSearchResult(
                    imageUrl = "https://cdn.example/full-a.jpg",
                    thumbnailUrl = "https://thumbs.example/thumb-a.jpg",
                    sourceHost = "cdn.example",
                    dimensionsLabel = "1600×900",
                    title = "Alpha",
                ),
                ImageSearchResult(
                    imageUrl = "https://cdn.example/full-b.jpg",
                    thumbnailUrl = null,
                    sourceHost = "cdn.example",
                    dimensionsLabel = "1600×900",
                    title = "Beta",
                ),
            )
        assertEquals(
            "https://thumbs.example/thumb-a.jpg",
            resolveImageSearchPreviewDisplayUrl("https://cdn.example/full-a.jpg", hits),
        )
        assertEquals(
            "https://thumbs.example/thumb-a.jpg",
            resolveImageSearchPreviewDisplayUrl(
                "https://cdn.example/full-a.jpg",
                emptyList(),
                selectedThumbnailPair = "https://cdn.example/full-a.jpg" to "https://thumbs.example/thumb-a.jpg",
            ),
        )
        assertEquals(
            "https://cdn.example/full-b.jpg",
            resolveImageSearchPreviewDisplayUrl("https://cdn.example/full-b.jpg", hits),
        )
        assertEquals(
            "https://custom.example/pasted.jpg",
            resolveImageSearchPreviewDisplayUrl("https://custom.example/pasted.jpg", hits),
        )
        assertNull(resolveImageSearchPreviewDisplayUrl(null, hits))
    }

    /** Verifies tapping a search tile reuses its cached thumbnail in the preview while Apply submits the full URL. */
    @Test
    fun tappingSearchResultReusesThumbnailForPreviewAndAppliesFullResolutionUrl() {
        val fullUrl = "https://cdn.example/high-res-0.jpg"
        val thumbUrl = "https://thumbs.example/thumb-0.jpg"
        val hits =
            listOf(
                ImageSearchResult(
                    imageUrl = fullUrl,
                    thumbnailUrl = thumbUrl,
                    sourceHost = "cdn.example",
                    dimensionsLabel = "2400×1200",
                    title = "Alpine Peak",
                ),
            )
        val cached = mutableMapOf<String, ImageBitmap>()
        val requestedUrls = mutableListOf<String>()
        var appliedUrl: String? = null

        composeRule.setUiOtherContent {
            ImageSearchSheet(
                initialUrl = "",
                header = "Profile banner",
                title = "Clever Pony",
                seed = "seed",
                urlLabel = "Banner URL",
                applyImageLabel = "Use this banner",
                applyInFlight = false,
                onApply = { appliedUrl = it },
                onDismiss = {},
                previewPresentation = ImagePreviewPresentation.Banner,
                searchClient =
                    object : ImageSearchClient {
                        override suspend fun search(query: String): List<ImageSearchResult> = if (query == "alpine") hits else emptyList()
                    },
                resultImageLoader = { url ->
                    requestedUrls += url
                    ImageBitmap(4, 2).also { cached[url] = it }
                },
                resultImageCacheLookup = { url -> cached[url] },
            )
        }

        composeRule.onNodeWithText("Image search").performTextInput("alpine")
        composeRule.onNodeWithContentDescription("Search").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(IMAGE_SEARCH_RESULTS_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(thumbUrl), requestedUrls)

        // Tapping the candidate tile updates the preview using the already-warm thumbnail (zero full-res fetch).
        composeRule.onNodeWithContentDescription("Alpine Peak").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertFalse("preview must not fetch full-res image on tile tap", fullUrl in requestedUrls)
        assertEquals(listOf(thumbUrl), requestedUrls)

        // Starting another search clears results, but the staged preview must keep the thumbnail (no full-res fetch).
        composeRule.onNodeWithText("Image search").performTextInput(" snow")
        composeRule.onNodeWithContentDescription("Search").performClick()
        composeRule.waitForIdle()
        assertFalse("new search must not trigger full-res preview fetch", fullUrl in requestedUrls)

        // Applying submits the full-resolution imageUrl.
        composeRule.onNodeWithText("Use this banner").assertIsEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(fullUrl, appliedUrl)
            assertTrue(fullUrl !in requestedUrls)
        }
    }
}
