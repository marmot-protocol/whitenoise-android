package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.QUICK_REACTIONS
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The searchable device row, account default and chat override use the same editor. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class QuickReactionJourneyScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Shows a device default, a different account list and one chat's override. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "quick_reactions",
                spec = QUICK_REACTIONS,
                device = listOf("🔥", "👍", "❤️", "😂", "😮", "😢"),
                account = listOf("🎉", "👍", "❤️", "😂", "😮", "😢"),
                chat = listOf("👀", "👍", "❤️", "😂", "😮", "😢", "🚀"),
                deviceRowTag = "settings.chats.quick_reactions",
            ) { appState -> ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {}) },
        )
    }
}
