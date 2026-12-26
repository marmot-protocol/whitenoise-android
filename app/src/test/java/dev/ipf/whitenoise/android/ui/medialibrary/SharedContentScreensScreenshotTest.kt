package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.setFeatureShotContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Captures actual category and destination chrome without platform media IO or invented library content. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SharedContentScreensScreenshotTest : ShotsComposeTest() {
    @Test fun categoryRowsLightOpenTheirExactDestination() {
        val opened = mutableListOf<SharedContentCategory>()
        val tile = sampleTile()
        val row = sampleRow()
        val tiles =
            emptyTiles().copy(
                visuals = listOf(tile),
                images = listOf(tile),
                urls = listOf(MediaInventory.UrlEntry("link", "alice", 1_700_000_000uL, "https://example.org")),
                files = listOf(row),
                voice = listOf(row),
            )
        renderCategories(tiles, onOpen = { opened += it })
        SharedContentCategory.entries.forEach { category ->
            composeRule.onNodeWithTag("shared.category.${category.name}").assertIsDisplayed().performClick()
        }
        assertEquals(SharedContentCategory.entries, opened)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_categories_light.png")
    }

    /** A chat with nothing shared, loaded or indexed, shows no section at all. */
    @Test fun emptyChatOmitsSharedSection() {
        renderCategories(emptyTiles(), history = emptySet())
        composeRule.onNodeWithText("Shared in chat").assertDoesNotExist()
        SharedContentCategory.entries.forEach { category ->
            composeRule.onNodeWithTag("shared.category.${category.name}").assertDoesNotExist()
        }
    }

    /** Older attachments outside the loaded window still list their categories from MDK's index. */
    @Test fun indexedHistoryListsOnlyCategoriesItHolds() {
        renderCategories(emptyTiles(), history = setOf(AttachmentCategoryFfi.AUDIO))
        composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
        composeRule.onNodeWithTag("shared.category.Voice").assertIsDisplayed()
        listOf("Media", "Documents", "Links").forEach {
            composeRule.onNodeWithTag("shared.category.$it").assertDoesNotExist()
        }
    }

    /** A picture-only chat lists only Photos and videos. */
    @Test fun pictureOnlyChatListsOnlyMediaRtlLargeFont() {
        val tile = sampleTile()
        renderCategories(
            emptyTiles().copy(visuals = listOf(tile), images = listOf(tile)),
            history = setOf(AttachmentCategoryFfi.IMAGE),
            rtl = true,
            fontScale = 2f,
        )
        composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
        composeRule.onNodeWithTag("shared.category.Media").assertIsDisplayed()
        listOf("Documents", "Voice", "Links").forEach {
            composeRule.onNodeWithTag("shared.category.$it").assertDoesNotExist()
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_media_only_rtl_200.png")
    }

    /** Image/video chips appear only when the chat holds both kinds. */
    @Test fun visualFiltersNeedBothImagesAndVideos() {
        val image = sampleTile()
        val video = image.copy(messageIdHex = "video", isVideo = true)
        assertFalse(emptyTiles().offersVisualFilters(setOf(AttachmentCategoryFfi.IMAGE)))
        assertFalse(emptyTiles().copy(images = listOf(image)).offersVisualFilters(null))
        assertTrue(emptyTiles().copy(images = listOf(image)).offersVisualFilters(setOf(AttachmentCategoryFfi.VIDEO)))
        assertTrue(emptyTiles().copy(images = listOf(image), videos = listOf(video)).offersVisualFilters(null))
        renderDestination(SharedContentCategory.Media, showFilters = false)
        SharedVisualFilter.entries.forEach {
            composeRule.onNodeWithTag("shared.filter.${it.name}").assertDoesNotExist()
        }
    }

    @Test fun mediaFiltersDarkPreserveSelectedCategoryAndDispatchChanges() {
        val filters = mutableListOf<SharedVisualFilter>()
        renderDestination(SharedContentCategory.Media, onFilter = { filters += it })
        composeRule.onNodeWithTag("shared.filter.Images").performClick().assertIsSelected()
        composeRule.onNodeWithTag("shared.filter.Videos").performClick().assertIsSelected()
        composeRule.onNodeWithTag("shared.filter.All").performClick().assertIsSelected()
        assertEquals(listOf(SharedVisualFilter.Images, SharedVisualFilter.Videos, SharedVisualFilter.All), filters)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_media_empty_dark.png")
    }

    @Test fun voiceEmptyAmoledKeepsTruthfulLoadedScope() {
        renderDestination(SharedContentCategory.Voice, amoled = true)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_voice_empty_amoled.png")
    }

    @Test fun documentsEmptyRtlLargeFontStaysReadable() {
        renderDestination(SharedContentCategory.Documents, rtl = true, fontScale = 2f)
        composeRule.onNodeWithTag("shared.destination.Documents").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_documents_empty_rtl_200.png")
    }

    /** Go to message in the real month list returns the message of its own row. */
    @Test fun sourceActionsInTheRealMonthListReturnEachExactMessage() {
        val jumped = mutableListOf<String>()
        val entries =
            listOf(
                MediaInventory.UrlEntry("first-message", "alice", 1_700_000_000uL, "https://example.org/first"),
                MediaInventory.UrlEntry("second-message", "bob", 1_700_000_001uL, "https://example.org/second"),
            )
        composeRule.setFeatureShotContent {
            SharedContentScaffold(
                category = SharedContentCategory.Links,
                filter = SharedVisualFilter.All,
                onFilter = {},
                onBack = {},
                loading = false,
            ) {
                MonthSectionedColumn(
                    sections = groupIntoMonthSections(entries) { it.recordedAt },
                    listState = rememberLazyListState(),
                    emptyLabel = "No links yet",
                    keyOf = { it.messageIdHex },
                    messageIdOf = { it.messageIdHex },
                    onJumpToMessage = { jumped += it },
                ) { link, _ -> Text(link.url) }
            }
        }
        composeRule.onNodeWithTag("shared.message.first-message").performClick()
        composeRule.onNodeWithTag("shared.message.second-message").performClick()
        assertEquals(listOf("first-message", "second-message"), jumped)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_links_month_source_light.png")
    }

    /** A full viewport of known links leaves history progress visible. */
    @Test fun knownLinksKeepHistoryProgressVisible() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val entries =
                List(12) { index ->
                    MediaInventory.UrlEntry(
                        "link-$index",
                        "alice",
                        1_700_000_000uL - index.toULong(),
                        "https://example.org/article-${index + 1}",
                    )
                }
            val tiles =
                emptyTiles().copy(
                    urls = entries,
                    urlSections = groupIntoMonthSections(entries.withIndex().toList()) { it.value.recordedAt },
                    linkStatus = SharedLinkStatus(loading = true, retry = null),
                )
            composeRule.setFeatureShotContent(darkTheme = true, amoled = true) {
                SharedContentScaffold(
                    category = SharedContentCategory.Links,
                    filter = SharedVisualFilter.All,
                    onFilter = {},
                    onBack = {},
                    loading = false,
                ) {
                    UrlLibraryTab(tiles, rememberLazyListState(), fixture.state) {}
                }
            }
            composeRule.onNodeWithText("https://example.org/article-1").assertIsDisplayed()
            composeRule.onNodeWithText("Loading shared content…").assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_links_loading_amoled.png")
        }
    }

    /** A failed scan offers retry, and a completed scan with no links has its own empty state. */
    @Test fun linksHistoryFailureShowsRetry() {
        MediaDownloadIntegrationFixture().use { fixture ->
            val tiles = emptyTiles()
            var status by mutableStateOf(SharedLinkStatus(loading = false, retry = {}))
            composeRule.setFeatureShotContent(darkTheme = true) {
                SharedContentScaffold(
                    category = SharedContentCategory.Links,
                    filter = SharedVisualFilter.All,
                    onFilter = {},
                    onBack = {},
                    loading = false,
                ) {
                    UrlLibraryTab(tiles.copy(linkStatus = status), rememberLazyListState(), fixture.state) {}
                }
            }
            composeRule.onNodeWithText("Retry").assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_links_retry_dark.png")
            composeRule.runOnIdle { status = SharedLinkStatus(loading = false, retry = null) }
            composeRule.onNodeWithText("No links yet").assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_content_links_empty_dark.png")
        }
    }

    private fun renderDestination(
        category: SharedContentCategory,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        showFilters: Boolean = true,
        onFilter: (SharedVisualFilter) -> Unit = {},
    ) {
        composeRule.setFeatureShotContent(darkTheme = true, amoled = amoled, fontScale = fontScale, rtl = rtl) {
            var filter by remember { mutableStateOf(SharedVisualFilter.All) }
            SharedContentScaffold(
                category = category,
                filter = filter,
                onFilter = {
                    filter = it
                    onFilter(it)
                },
                onBack = {},
                loading = false,
                showFilters = showFilters,
            ) {
                SharedContentEmptyState(
                    stringResource(
                        when (category) {
                            SharedContentCategory.Media -> R.string.shared_content_empty
                            SharedContentCategory.Links -> R.string.shared_media_empty_urls
                            SharedContentCategory.Documents -> R.string.shared_media_empty_files
                            SharedContentCategory.Voice -> R.string.shared_media_empty_voice
                        },
                    ),
                )
            }
        }
    }

    private fun renderCategories(
        tiles: SharedMediaTiles,
        history: Set<AttachmentCategoryFfi>? = null,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        onOpen: (SharedContentCategory) -> Unit = {},
    ) {
        composeRule.setFeatureShotContent(fontScale = fontScale, rtl = rtl) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    SharedContentCategories(tiles, history, onOpen = onOpen)
                }
            }
        }
    }

    private fun emptyTiles() = buildVisibleSharedMediaTiles(emptyList(), null, emptySet(), emptySet(), 1uL)

    private fun sampleTile() = SharedMediaTile("picture", 0, sampleReference(), false, 1_700_000_000uL, "alice", false)

    private fun sampleRow() = SharedMediaRow("attachment", 0, sampleReference(), false, 1_700_000_000uL, "alice")

    private fun sampleReference() =
        StateRecords.attachmentReference(
            fileName = "attachment.jpg",
            mediaType = "image/jpeg",
            locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://example.org/attachment")),
            sourceEpoch = 0uL,
        )
}
