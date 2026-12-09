package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.SystemFolderKind
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseHeaderScroll
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Actual pill/header geometry across themes, logical direction and font scale using local fixtures. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatFolderPillsScreenshotTest : ShotsComposeV2Test() {
    @Test fun light() = capture("folder_pills_light")

    @Test fun dark() = capture("folder_pills_dark", dark = true)

    @Test fun amoled() = capture("folder_pills_amoled", dark = true, amoled = true)

    @Test fun scrolled() = capture("folder_pills_scrolled", scrolled = true)

    @Test fun largeRtl() = capture("folder_pills_rtl_200", dark = true, rtl = true)

    @Test fun empty() = capture("folder_pills_empty", empty = true)

    @Test fun renamedDefault() = capture("folder_pills_renamed_default", selected = "unread")

    @Test fun chatsUnreadInFolder() = capture("folder_pills_chats_unread_folder", selected = "unread", unread = 12uL)

    /** Totals from 1,000 cap visually at `999+` in dark theme (#2970). */
    @Test fun chatsUnreadCappedDark() =
        capture(
            "folder_pills_chats_unread_amoled",
            dark = true,
            amoled = true,
            unread = 1000uL,
        )

    @Test fun chatsUnreadLargeRtl() = capture("folder_pills_chats_unread_rtl", rtl = true, unread = 99uL)

    @Test
    @Config(sdk = [36], qualifiers = "en-w360dp-h780dp-xxhdpi")
    fun highDensity() = capture("folder_pills_amoled_xxhdpi", dark = true, amoled = true)

    @OptIn(ExperimentalMaterial3Api::class)
    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scrolled: Boolean = false,
        empty: Boolean = false,
        selected: String? = null,
        unread: ULong? = null,
    ) {
        val chips =
            listOf(
                ChatFolderChipModel("home", SystemFolderKind.CHATS, "", 0, unfilteredHome = true),
                ChatFolderChipModel("unread", SystemFolderKind.UNREAD, "Catch up", 125),
                ChatFolderChipModel("work", null, "A long work folder name", 2),
                ChatFolderChipModel("archive", SystemFolderKind.ARCHIVED, "", 0),
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f) {
                val behavior = TopAppBarDefaults.pinnedScrollBehavior()
                behavior.state.heightOffsetLimit = -64f
                behavior.state.contentOffset = if (scrolled) -128f else 0f
                CompositionLocalProvider(
                    LocalWhiteNoiseHeaderScroll provides behavior,
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                        Column {
                            ChatFolderPills(
                                if (empty) emptyList() else chips,
                                selected,
                                {},
                                {},
                                {},
                                chatsUnreadCount = unread,
                            )
                        }
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
