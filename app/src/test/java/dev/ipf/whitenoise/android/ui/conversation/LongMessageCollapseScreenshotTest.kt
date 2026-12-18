package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingJourney
import dev.ipf.whitenoise.android.ui.settings.captureScopedSettingJourney
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The light journey of Collapse long messages from Settings → Chats through Chat defaults to one chat. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class LongMessageCollapseScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Device Off in Settings → Chats, account On on Chat defaults, one chat Off. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "long_message_collapse",
                spec = LONG_MESSAGE_COLLAPSE,
                device = false,
                account = true,
                chat = false,
                deviceRowTag = "settings.chats.collapse_long_messages",
            ) { appState -> ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {}) },
        )
    }
}
