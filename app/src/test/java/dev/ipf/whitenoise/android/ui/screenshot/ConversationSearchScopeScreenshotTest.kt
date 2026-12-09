package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.material3.Surface
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_SEARCH_FILTER_MENU_TAG
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchChatFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterControlsRow
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterMenu
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ConversationSearchScopeScreenshotTest : ShotsComposeV2Test() {
    @Test fun scopeLight() = capture("conversation_search_scope_light", dark = false)

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun scopeLargeRtl() = capture("conversation_search_scope_large_rtl", dark = false, rtl = true)

    @Test fun filtersLight() = capture("conversation_search_filters_light", dark = false, menu = true)

    private fun capture(
        name: String,
        dark: Boolean,
        rtl: Boolean = false,
        menu: Boolean = false,
    ) {
        val chat = GlobalSearchChatFilter("community", "Community")
        val state = GlobalSearchState(isOpen = true, chatFilters = setOf(chat))
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface {
                    if (menu) {
                        GlobalSearchFilterMenu(
                            expanded = true,
                            state = state,
                            onDismiss = {},
                            onCategory = {},
                            onClearAll = {},
                            conversationScope = true,
                        )
                    } else {
                        GlobalSearchFilterControlsRow(
                            state = state,
                            onRemoveFilter = {},
                            onClearAll = {},
                            conversationScope = chat,
                            onSearchOtherChats = {},
                        )
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag(
                if (menu) CHAT_LIST_SEARCH_FILTER_MENU_TAG else "search-scope-controls",
            ).captureRoboImage("src/test/snapshots/$name.png")
    }
}
