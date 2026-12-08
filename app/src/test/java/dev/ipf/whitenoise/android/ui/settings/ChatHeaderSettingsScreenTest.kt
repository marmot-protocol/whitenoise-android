package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The chat header shortcut list: check-mark rows and deterministic visuals. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ChatHeaderSettingsScreenTest {
    @get:Rule val rule = createComposeRule()

    /** Records the default list with every shortcut unchecked. */
    @Test fun light() = screen("light")

    /** Records the default list with dark-theme surface and text contrast. */
    @Test fun dark() = screen("dark", dark = true)

    /** Records the default list against the AMOLED surface tokens. */
    @Test fun amoled() = screen("amoled", dark = true, amoled = true)

    /** Records every shortcut checked at once. */
    @Test fun allChecked() = screen("all_checked", shortcuts = ALL)

    /** Records every shortcut checked, mirrored at twice the default text scale. */
    @Test fun allCheckedLargeRtl() = screen("all_checked_large_rtl", shortcuts = ALL, scale = 2f, rtl = true)

    /** Each row is a whole-row check box that reports its state and toggles its own shortcut. */
    @Test fun rowsAreCheckBoxesThatToggleTheirShortcut() {
        val toggled = mutableListOf<HeaderShortcut>()
        rule.setContent {
            WhiteNoiseTheme { ChatHeaderSettingsContent(listOf(HeaderShortcut.Search), { toggled += it }, {}) }
        }
        rule
            .onNodeWithTag("chatHeader.search")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
            .performClick()
        rule
            .onNodeWithTag("chatHeader.read_aloud")
            .performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .performClick()
        rule.onNodeWithTag("chatHeader.disappearing").assertDoesNotExist()
        assertEquals(listOf(HeaderShortcut.Search, HeaderShortcut.ReadAloud), toggled)
    }

    /** With two shortcuts checked the third row stays enabled and adds itself after them. */
    @Test fun aThirdShortcutCanBeChecked() {
        val toggled = mutableListOf<HeaderShortcut>()
        rule.setContent {
            WhiteNoiseTheme {
                ChatHeaderSettingsContent(
                    listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute),
                    { toggled += it },
                    {},
                )
            }
        }
        rule
            .onNodeWithTag("chatHeader.read_aloud")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(listOf(HeaderShortcut.ReadAloud), toggled)
    }

    /** Without a speech engine Read aloud is not offered, unless it is still checked. */
    @Test fun readAloudNeedsASpeechEngineUnlessAlreadyChecked() {
        val toggled = mutableListOf<HeaderShortcut>()
        var shortcuts by mutableStateOf(listOf(HeaderShortcut.Search))
        rule.setContent {
            WhiteNoiseTheme {
                ChatHeaderSettingsContent(shortcuts, { toggled += it }, {}, readAloudAvailable = false)
            }
        }
        rule.onNodeWithTag("chatHeader.mute").assertExists()
        rule.onNodeWithTag("chatHeader.read_aloud").assertDoesNotExist()
        shortcuts = listOf(HeaderShortcut.Search, HeaderShortcut.ReadAloud)
        rule
            .onNodeWithTag("chatHeader.read_aloud")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(listOf(HeaderShortcut.ReadAloud), toggled)
    }

    /** The session title default is a switch below the shortcuts that reports the new value. */
    @Test fun agentSessionTitleSwitchReportsTheNewDefault() {
        val changes = mutableListOf<Boolean>()
        rule.setContent {
            WhiteNoiseTheme {
                ChatHeaderSettingsContent(
                    emptyList(),
                    {},
                    {},
                    agentSessionTitle = true,
                    onAgentSessionTitleChange = { changes += it },
                )
            }
        }
        rule
            .onNodeWithTag("chatHeader.agent_session_title_default")
            .performScrollTo()
            .assertIsOn()
            .performClick()
        assertEquals(listOf(false), changes)
    }

    /** Mounts the stateless screen under controlled theme, direction, text scale and chosen shortcuts. */
    private fun screen(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
        shortcuts: List<HeaderShortcut> = emptyList(),
    ) {
        rule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = scale) {
                    ChatHeaderSettingsContent(shortcuts, {}, {})
                }
            }
        }
        rule.onRoot().captureRoboImage("src/test/snapshots/chat_header_settings_$name.png")
    }

    private companion object {
        val ALL = HeaderShortcut.entries.toList()
    }
}
