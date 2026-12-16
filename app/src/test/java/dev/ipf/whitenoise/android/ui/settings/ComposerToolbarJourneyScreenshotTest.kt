package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The composer toolbar journey from the device toolbar in Settings → Chats to one chat's own toolbar. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ComposerToolbarJourneyScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val clock = ShotsClockRule()

    /** Device Camera, Gallery and Emoji, account Gallery only, and one chat that pins Camera and Poll. */
    @Test
    fun journeyLight() {
        composeRule.captureScopedSettingJourney(
            ScopedSettingJourney(
                feature = "composer_toolbar",
                spec = COMPOSER_TOOLBAR,
                device = toolbar(ComposerShortcut.Camera, ComposerShortcut.Gallery, ComposerShortcut.Emoji),
                account = toolbar(ComposerShortcut.Gallery),
                chat = toolbar(ComposerShortcut.Camera, ComposerShortcut.Poll),
                deviceRowTag = "settings.chats.composer",
            ) { appState -> ChatsScreen(appState = appState, onBack = {}, onOpenDetail = {}) },
        )
    }

    /** Places the journey's pinned shortcuts beside More on the left. */
    private fun toolbar(vararg shortcuts: ComposerShortcut) =
        ComposerToolbarSettings(shortcuts = listOf(ComposerShortcut.More) + shortcuts, rightShortcuts = emptySet())
}
