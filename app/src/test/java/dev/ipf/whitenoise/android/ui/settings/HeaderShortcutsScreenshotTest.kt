package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The header shortcuts journey from the device list in Settings → Chats to one chat's own list. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class HeaderShortcutsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Device Search and Mute, account Members only, and one chat that keeps just Search. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "header_shortcuts",
                spec = HEADER_SHORTCUTS,
                device = listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute),
                account = listOf(HeaderShortcut.Members),
                chat = listOf(HeaderShortcut.Search),
                deviceRowTag = "settings.chats.chat_header",
            ) { appState -> ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {}) },
        )
    }
}
