package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.EmojiSetEmojiFfi
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetInstallProgressFfi
import dev.ipf.marmotkit.InstalledEmojiSetStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.EmojiSetSuggestionNotice
import dev.ipf.whitenoise.android.state.EmojiSetSuggestions
import dev.ipf.whitenoise.android.state.EmojiSetsState
import dev.ipf.whitenoise.android.state.emojiSetFixture
import dev.ipf.whitenoise.android.ui.settings.EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG
import dev.ipf.whitenoise.android.ui.settings.EmojiSetSuggestionActions
import dev.ipf.whitenoise.android.ui.settings.EmojiSetsContent
import dev.ipf.whitenoise.android.ui.settings.emojiSetSuggestionInstallTestTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The browser's suggestions from the account's own emoji list (#5819), between Installed and Discover. */
@Config(qualifiers = "en-w360dp-h1100dp-mdpi")
class EmojiSetSuggestionsScreenshotTest : ShotsComposeTest() {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Installed, two suggestions with their image hosts and Install, then Discover without the suggested set. */
    @Test fun populatedLight() {
        val installs = mutableListOf<String>()
        val shown = mutableListOf<String>()
        render(populated(), onInstall = { installs += it.coordinate }, onShow = { shown += it.coordinate })
        composeRule.onAllNodesWithText(LONG_TITLE).assertCountEquals(1)
        composeRule.onNodeWithText("cdn.emoji.example", substring = true).assertExists()
        val installGarden = context.getString(R.string.emoji_sets_suggestion_install_description, "Garden")
        composeRule
            .onNodeWithTag(emojiSetSuggestionInstallTestTag(Garden.coordinate))
            .assertContentDescriptionEquals(installGarden)
        capture("populated_light")
        composeRule.onNodeWithTag(emojiSetSuggestionInstallTestTag(Garden.coordinate)).performClick()
        composeRule.onNodeWithText("Garden").performClick()
        assertEquals("Install acts on its own row", listOf(Garden.coordinate), installs)
        assertEquals("The title opens the preview", listOf(Garden.coordinate), shown)
    }

    /** The same installed, suggested and discovered rows retain contrast in dark mode. */
    @Test fun populatedDark() {
        render(populated(), dark = true)
        capture("populated_dark")
    }

    /** Long titles and host lists wrap, and Install keeps its own line, mirrored at 200% text on AMOLED. */
    @Test fun populatedAmoledRtlLarge() {
        render(populated(), dark = true, amoled = true, rtl = true)
        capture("populated_amoled_rtl_large")
    }

    /** The list read shows its own progress while the installed rows stay usable. */
    @Test fun loadingLight() {
        render(EmojiSetsState(sets = listOf(Installed), suggestions = EmojiSetSuggestions(loading = true)))
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_suggestions_loading)).assertExists()
        composeRule.onNodeWithTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG).assertDoesNotExist()
        capture("loading_light")
    }

    /** A failed read shows one notice whose Retry repeats only the list read. */
    @Test fun errorLight() {
        var retries = 0
        render(
            EmojiSetsState(
                sets = listOf(Installed),
                suggestions = EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Error),
            ),
            onRetry = { retries++ },
        )
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_suggestions_error)).assertExists()
        capture("error_light")
        composeRule.onNodeWithTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG).performClick()
        assertEquals(1, retries)
    }

    /** The installing row shows MDK's progress and Cancel; every other row and action waits. */
    @Test fun installingLight() {
        var cancels = 0
        val state =
            populated().copy(
                busy = true,
                progress = EmojiSetInstallProgressFfi(5u, 12u, 0u),
                suggestions = populated().suggestions.copy(installing = Garden.coordinate),
            )
        render(state, onCancel = { cancels++ })
        composeRule.onNodeWithTag(emojiSetSuggestionInstallTestTag(Garden.coordinate)).assertDoesNotExist()
        composeRule.onNodeWithTag(emojiSetSuggestionInstallTestTag(LongSet.coordinate)).assertIsNotEnabled()
        capture("installing_light")
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(1, cancels)
    }

    /** A successful read with nothing left to install leaves no heading behind. */
    @Test fun completeEmptyHasNoSection() {
        render(EmojiSetsState(sets = listOf(Installed), suggestions = EmojiSetSuggestions(listOf(Installed))))
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_section_suggested)).assertDoesNotExist()
        composeRule.onNodeWithTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG).assertDoesNotExist()
    }

    /** Search never shows a personal-list status, including a pending read or retryable notices. */
    @Test fun searchHidesLoadingSuggestions() {
        assertSearchHidesSuggestions(EmojiSetSuggestions(loading = true))
    }

    /** A search cannot expose a Retry for an unrelated personal-list error. */
    @Test fun searchHidesErrorSuggestions() {
        assertSearchHidesSuggestions(EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Error))
    }

    /** Incomplete personal-list metadata stays out of search results. */
    @Test fun searchHidesIncompleteSuggestions() {
        assertSearchHidesSuggestions(EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Incomplete))
    }

    /** Pending and failed personal reads do not claim that the library is empty. */
    @Test fun loadingSuggestionsSuppressEmptyState() {
        assertSuggestionsSuppressEmpty(EmojiSetSuggestions(loading = true))
    }

    /** An unavailable personal list must not be presented as an empty library. */
    @Test fun errorSuggestionsSuppressEmptyState() {
        assertSuggestionsSuppressEmpty(EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Error))
    }

    /** An incomplete read keeps its notice instead of claiming there are no sets. */
    @Test fun incompleteSuggestionsSuppressEmptyState() {
        assertSuggestionsSuppressEmpty(EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Incomplete))
    }

    /** Discovery must finish before Retry can read the personal list. */
    @Test fun retryWaitsForDiscovery() {
        val suggestions = EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Error)
        render(EmojiSetsState(discovering = true, suggestions = suggestions))
        composeRule.onNodeWithTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG).assertIsNotEnabled()
    }

    /** A refreshing list cannot start an install or navigate through a stale suggestion. */
    @Test fun refreshingSuggestionsDisableRowActions() {
        render(EmojiSetsState(suggestions = EmojiSetSuggestions(candidates = listOf(Garden), loading = true)))
        composeRule.onNodeWithTag(emojiSetSuggestionInstallTestTag(Garden.coordinate)).assertIsNotEnabled()
        composeRule.onNodeWithText("Garden").assertIsNotEnabled()
    }

    /** Cancel stays reachable when an installing suggestion disappears from the visible list. */
    @Test fun missingInstallingRowKeepsCancel() {
        var cancels = 0
        render(
            EmojiSetsState(
                busy = true,
                progress = EmojiSetInstallProgressFfi(1u, 2u, 0u),
                suggestions = EmojiSetSuggestions(installing = Garden.coordinate),
            ),
            onCancel = { cancels++ },
        )
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(1, cancels)
    }

    /** The browser renders partial-install feedback even after the suggestion moves to Installed. */
    @Test fun installedWithSkipsIsVisible() {
        render(EmojiSetsState(sets = listOf(Installed), installedWithSkips = 2))
        val skipped = context.resources.getQuantityString(R.plurals.emoji_sets_skipped, 2, 2)
        composeRule.onNodeWithText(skipped).assertExists()
    }

    /** Checks the entire personal-list status is absent while search can show its own empty result. */
    private fun assertSearchHidesSuggestions(suggestions: EmojiSetSuggestions) {
        render(EmojiSetsState(searched = true, suggestions = suggestions))
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_section_suggested)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_suggestions_loading)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_suggestions_error)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_suggestions_incomplete)).assertDoesNotExist()
        composeRule.onNodeWithTag(EMOJI_SET_SUGGESTIONS_RETRY_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_empty)).assertExists()
    }

    /** Checks personal-list feedback takes precedence over the empty-library explanation. */
    private fun assertSuggestionsSuppressEmpty(suggestions: EmojiSetSuggestions) {
        render(EmojiSetsState(suggestions = suggestions))
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_section_suggested)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.emoji_sets_empty)).assertDoesNotExist()
    }

    private fun populated() =
        EmojiSetsState(
            sets = listOf(Installed, Garden, Ocean),
            suggestions = EmojiSetSuggestions(candidates = listOf(Installed, LongSet, Garden)),
        )

    @Suppress("LongParameterList")
    private fun render(
        state: EmojiSetsState,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        onInstall: (EmojiSetFfi) -> Unit = {},
        onShow: (EmojiSetFfi) -> Unit = {},
        onRetry: () -> Unit = {},
        onCancel: () -> Unit = {},
    ) {
        val actions = EmojiSetSuggestionActions(onInstall = onInstall, onRetry = onRetry)
        composeRule.setContent {
            Themed(dark, amoled, rtl) {
                EmojiSetsContent(
                    state = state,
                    onBack = {},
                    onSearch = {},
                    onShow = onShow,
                    images = null,
                    onInstall = {},
                    onCancel = onCancel,
                    onRemove = {},
                    suggestionActions = actions,
                )
            }
        }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/emoji_set_suggestions_$name.png")
    }
}

@Composable
private fun Themed(
    dark: Boolean,
    amoled: Boolean,
    rtl: Boolean,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalDensity provides Density(1f, if (rtl) 2f else 1f),
        LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        WhiteNoiseTheme(darkTheme = dark, amoled = amoled, content = content)
    }
}

private const val LONG_TITLE = "Hand-drawn woodland creatures for every season of the year"

private val Installed =
    emojiSetFixture().copy(installed = InstalledEmojiSetStateFfi("old", 0u, 0u, 1u, 100u, false))

private fun listed(
    identifier: String,
    title: String,
    hosts: List<String>,
): EmojiSetFfi =
    emojiSetFixture().copy(
        coordinate = "30030:${"3".repeat(64)}:$identifier",
        authorPubkeyHex = "3".repeat(64),
        identifier = identifier,
        eventIdHex = "$identifier-v1",
        title = title,
        imageUrl = null,
        emoji = hosts.mapIndexed { index, host -> EmojiSetEmojiFfi("$identifier$index", "https://$host/$index.png") },
    )

private val LongSet =
    listed(
        "woodland",
        LONG_TITLE,
        listOf("cdn.emoji.example", "art.example.org", "images.example.net", "media.example.com", "pics.example.io"),
    )

private val Garden = listed("garden", "Garden", listOf("garden.example", "garden.example"))

private val Ocean =
    emojiSetFixture().copy(
        coordinate = "30030:${"2".repeat(64)}:ocean",
        identifier = "ocean",
        title = "Ocean waves",
    )
