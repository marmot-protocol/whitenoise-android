package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.search.GlobalSearchDateFilterSelection
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_SEARCH_FILTER_DIALOG_TAG
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterCategory
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterOptions
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterPicker
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFolderOption
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.search.GLOBAL_SEARCH_CONTENT_FILTER_TAG
import dev.ipf.whitenoise.android.ui.search.GLOBAL_SEARCH_DATE_DIALOG_TAG
import dev.ipf.whitenoise.android.ui.search.GlobalSearchContentFilterChips
import dev.ipf.whitenoise.android.ui.search.GlobalSearchDateCustomStage
import dev.ipf.whitenoise.android.ui.search.GlobalSearchDateFilterDialog
import dev.ipf.whitenoise.android.ui.search.globalSearchContentChipTag
import org.junit.Test
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@Config(qualifiers = "w360dp-h780dp-mdpi")
class GlobalSearchFilterScreenshotTest : ShotsComposeV2Test() {
    @Test fun dateFilterPresetsDark() {
        renderDateDialog(selection = GlobalSearchDateFilterSelection.Last7Days)
        composeRule
            .onNodeWithTag(GLOBAL_SEARCH_DATE_DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/global_search_date_filter_presets_dark.png")
    }

    @Test fun customRangeReversedErrorDark() {
        renderDateDialog(
            customStage =
                GlobalSearchDateCustomStage.Review(
                    from = LocalDate.of(2026, 8, 12),
                    to = LocalDate.of(2026, 8, 10),
                    snapshottedZoneId = ZoneId.of("America/New_York"),
                ),
        )
        composeRule
            .onNodeWithTag(GLOBAL_SEARCH_DATE_DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/global_search_date_filter_reversed_error_dark.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun contentFilterChipsRtlLargeFontLight() {
        renderContentChips(
            selection = GlobalSearchContentFilterSelection(selectedKinds = GlobalSearchContentKind.entries.toSet()),
            look = ShotsLook.LargeRtl,
        )
        composeRule
            .onNodeWithTag(globalSearchContentChipTag(GlobalSearchContentKind.ANY_ATTACHMENT))
            .performScrollTo()
        composeRule
            .onNodeWithTag(GLOBAL_SEARCH_CONTENT_FILTER_TAG)
            .captureRoboImage("src/test/snapshots/global_search_content_filter_rtl_large_font_light.png")
    }

    @Test fun contentFilterDialogSelectedDark() {
        renderFilterPicker(
            state =
                GlobalSearchState(
                    isOpen = true,
                    openFilterCategory = GlobalSearchFilterCategory.Content,
                    contentFilterSelection =
                        GlobalSearchContentFilterSelection(
                            selectedKinds =
                                setOf(
                                    GlobalSearchContentKind.TEXT,
                                    GlobalSearchContentKind.IMAGES_VIDEO,
                                ),
                        ),
                ),
        )
        composeRule
            .onNodeWithTag(CHAT_LIST_SEARCH_FILTER_DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/global_search_content_filter_dialog_selected_dark.png")
    }

    @Test fun folderFilterDialogLight() {
        renderFilterPicker(
            state =
                GlobalSearchState(
                    isOpen = true,
                    openFilterCategory = GlobalSearchFilterCategory.Folder,
                    folderFilters = setOf("family"),
                ),
            options =
                GlobalSearchFilterOptions(
                    folders =
                        listOf(
                            GlobalSearchFolderOption("family", "Family"),
                            GlobalSearchFolderOption("work", "Work"),
                        ),
                ),
            look = ShotsLook.Light,
        )
        composeRule
            .onNodeWithTag(CHAT_LIST_SEARCH_FILTER_DIALOG_TAG)
            .captureRoboImage("src/test/snapshots/global_search_folder_filter_dialog_light.png")
    }

    @Test fun contentFilterChipsSelectedDark() {
        renderContentChips(
            selection =
                GlobalSearchContentFilterSelection(
                    selectedKinds =
                        setOf(
                            GlobalSearchContentKind.TEXT,
                            GlobalSearchContentKind.IMAGES_VIDEO,
                            GlobalSearchContentKind.ANY_ATTACHMENT,
                        ),
                ),
        )
        composeRule
            .onNodeWithTag(GLOBAL_SEARCH_CONTENT_FILTER_TAG)
            .captureRoboImage("src/test/snapshots/global_search_content_filter_selected_dark.png")
    }

    private fun renderDateDialog(
        selection: GlobalSearchDateFilterSelection = GlobalSearchDateFilterSelection.AnyTime,
        customStage: GlobalSearchDateCustomStage? = null,
    ) {
        composeRule.setThemedSurface(ShotsLook.Dark) {
            Box(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                GlobalSearchDateFilterDialog(
                    selection = selection,
                    customStage = customStage,
                    onDismiss = {},
                    onApply = {},
                    onCustomStageChange = {},
                    nowMillis = { FIXED_NOW_MILLIS },
                    zoneId = { ZoneId.of("America/New_York") },
                )
            }
        }
    }

    private fun renderFilterPicker(
        state: GlobalSearchState,
        options: GlobalSearchFilterOptions = GlobalSearchFilterOptions(),
        look: ShotsLook = ShotsLook.Dark,
    ) {
        composeRule.setThemedSurface(look) {
            Box(modifier = Modifier.fillMaxWidth()) {
                GlobalSearchFilterPicker(
                    state = state,
                    options = options,
                    onStateChange = { _ -> },
                    nowMillis = { FIXED_NOW_MILLIS },
                    zoneId = { ZoneId.of("America/New_York") },
                )
            }
        }
    }

    private fun renderContentChips(
        selection: GlobalSearchContentFilterSelection,
        look: ShotsLook = ShotsLook.Dark,
    ) {
        composeRule.setScaledSurface(look) {
            Box(modifier = Modifier.fillMaxWidth()) {
                GlobalSearchContentFilterChips(selection = selection, onSelectionChange = {})
            }
        }
    }

    private companion object {
        private const val FIXED_NOW_MILLIS = 1_786_462_800_000L
    }
}
