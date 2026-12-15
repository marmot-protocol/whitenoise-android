package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS_SETTING
import dev.ipf.whitenoise.android.state.BubbleColorPair
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleSide
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.actionColorArgb
import dev.ipf.whitenoise.android.state.bubbleColorArgb
import dev.ipf.whitenoise.android.state.defaultBubbleColors
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateActionColor
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubblePresentation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Stored account and chat colours survive AMOLED and provide its custom bubble outlines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountColorThemeRestorationTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** AMOLED uses a saved bubble colour as its outline while light mode restores it as the fill. */
    @Test fun amoledUsesStoredBubbleColorAsBorderAndLightRestoresFill() {
        val appState = stateWithSavedColors()
        var renderedAction = Color.Unspecified
        var renderedBubble = 0L
        var renderedBorder: Long? = null
        composeRule.setContent {
            val amoled = appState.themeMode == AppThemeMode.Amoled
            val theme = if (amoled) BubbleTheme.Amoled else BubbleTheme.Light
            WhiteNoiseTheme(darkTheme = amoled, amoled = amoled, accentColorArgb = appState.actionColorArgb(theme)) {
                val action = accountActionColors(appState)
                val bubble =
                    messageBubblePresentation(
                        deleted = false,
                        mine = true,
                        customArgb = appState.bubbleColorArgb(theme, BubbleSide.Mine, CHAT, "alice"),
                    )
                SideEffect {
                    renderedAction = action.container
                    renderedBubble = bubble.backgroundArgb
                    renderedBorder = bubble.borderOverrideArgb
                }
            }
        }
        composeRule.runOnIdle {
            assertEquals(Color(LIGHT_ACCENT), renderedAction)
            assertEquals(CHAT_COLOR, renderedBubble)
            appState.updateThemeMode(AppThemeMode.Amoled)
        }
        composeRule.runOnIdle {
            assertEquals(Color.White, renderedAction)
            assertEquals(0xFF000000L, renderedBubble)
            assertEquals(CHAT_COLOR, renderedBorder)
            assertEquals(AMOLED_ACCENT, appState.actionColorArgb(BubbleTheme.Amoled))
            assertEquals(AMOLED_ACCENT, appState.defaultBubbleColors(BubbleTheme.Amoled).mine)
            assertEquals(CHAT_COLOR, appState.bubbleColorArgb(BubbleTheme.Amoled, BubbleSide.Mine, CHAT, "alice"))
            appState.updateThemeMode(AppThemeMode.Light)
        }
        composeRule.runOnIdle {
            assertEquals(Color(LIGHT_ACCENT), renderedAction)
            assertEquals(CHAT_COLOR, renderedBubble)
            assertEquals(LIGHT_ACCENT, appState.actionColorArgb(BubbleTheme.Light))
        }
    }

    /** Seeds existing preferences so the test measures rendering without mutating those saved values. */
    private fun stateWithSavedColors(): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            UiOtherFixtures.appState(
                context,
                "alice",
                accounts = listOf(UiOtherFixtures.account("alice", "aa")),
                draftStore = DraftStore.forContext(context),
            )
        appState.updateThemeMode(AppThemeMode.Light)
        appState.updateActionColor(BubbleTheme.Light, LIGHT_ACCENT)
        appState.updateActionColor(BubbleTheme.Amoled, AMOLED_ACCENT)
        val owner = requireNotNull(appState.settingOwner("alice"))
        val chat =
            BubbleColors.THEME
                .with(BubbleTheme.Light, BubbleColorPair(CHAT_COLOR, null))
                .with(BubbleTheme.Amoled, BubbleColorPair(CHAT_COLOR, null))
        runBlocking {
            val account = BubbleColors.THEME.with(BubbleTheme.Amoled, BubbleColorPair(AMOLED_ACCENT, null))
            appState.saveSetting(BUBBLE_COLORS_SETTING, SettingScope.Account(owner), account).getOrThrow()
            appState.saveSetting(BUBBLE_COLORS_SETTING, SettingScope.Chat(owner, CHAT), chat).getOrThrow()
        }
        return appState
    }

    private companion object {
        const val LIGHT_ACCENT = 0xFFB91C1CL
        const val AMOLED_ACCENT = 0xFF15803DL
        const val CHAT_COLOR = 0xFF0E7490L
        const val CHAT = "c0ffee"
    }
}
