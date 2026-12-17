package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.ui.setUiOtherContent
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
        rule.setUiOtherContent {
            ChatHeaderSettingsContent(listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute), { toggled += it }, {})
        }
        rule
            .onNodeWithTag("chatHeader.read_aloud")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(listOf(HeaderShortcut.ReadAloud), toggled)
    }

    @Test fun readAloudNeedsASpeechEngineUnlessAlreadyChecked() {
        val toggled = mutableListOf<HeaderShortcut>()
        var shortcuts by mutableStateOf(listOf(HeaderShortcut.Search))
        rule.setUiOtherContent {
            ChatHeaderSettingsContent(shortcuts, { toggled += it }, {}, readAloudAvailable = false)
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

    /** The account and chat editors offer the same list: Read aloud needs a speech engine unless already checked. */
    @Test fun editorsOfferReadAloudLikeTheDevicePage() {
        val withoutReadAloud = HeaderShortcut.entries - HeaderShortcut.ReadAloud
        assertEquals(HeaderShortcut.entries, offeredHeaderShortcuts(emptyList(), readAloudAvailable = true))
        val searchOnly = listOf(HeaderShortcut.Search)
        assertEquals(withoutReadAloud, offeredHeaderShortcuts(searchOnly, readAloudAvailable = false))
        assertEquals(
            HeaderShortcut.entries,
            offeredHeaderShortcuts(listOf(HeaderShortcut.ReadAloud), readAloudAvailable = false),
        )
    }

    /** Closing a reopened dialog cannot undo the previous save when its value arrives during the visit. */
    @Test fun dismissingAnUntouchedEditorKeepsTheNewlyCommittedShortcuts() {
        var saved by mutableStateOf(listOf(HeaderShortcut.Search))
        val edits = mutableListOf<List<HeaderShortcut>?>()
        val context = ApplicationProvider.getApplicationContext<Context>()
        rule.setUiOtherContent {
            HeaderShortcutsEditor.Editor(
                ScopedSettingEditRequest(
                    explicit = saved,
                    parent = ResolvedSetting(emptyList<HeaderShortcut>(), SettingSource.Factory, null),
                    onDismiss = {},
                    onSelect = { edits += it },
                ),
            )
        }

        rule.runOnIdle { saved = listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute) }
        rule.onNodeWithTag("chatHeader.mute").assertIsOn()
        rule.onNodeWithText(context.getString(R.string.done)).performClick()
        rule.runOnIdle { assertEquals(emptyList<List<HeaderShortcut>?>(), edits) }
    }

    /** Two toggles delivered in one frame both contribute to the saved shortcut order. */
    @Test fun rapidEditorTogglesKeepBothChoices() {
        val edits = mutableListOf<List<HeaderShortcut>?>()
        val context = ApplicationProvider.getApplicationContext<Context>()
        rule.setUiOtherContent {
            HeaderShortcutsEditor.Editor(
                ScopedSettingEditRequest(
                    explicit = null,
                    parent = ResolvedSetting(emptyList<HeaderShortcut>(), SettingSource.Factory, null),
                    onDismiss = {},
                    onSelect = { edits += it },
                ),
            )
        }
        val search = rule.onNodeWithTag("chatHeader.search").fetchSemanticsNode().config[SemanticsActions.OnClick]
        val mute = rule.onNodeWithTag("chatHeader.mute").fetchSemanticsNode().config[SemanticsActions.OnClick]
        rule.runOnIdle {
            checkNotNull(search.action).invoke()
            checkNotNull(mute.action).invoke()
        }
        rule.onNodeWithText(context.getString(R.string.done)).performClick()

        rule.runOnIdle { assertEquals(listOf(listOf(HeaderShortcut.Search, HeaderShortcut.MuteUnmute)), edits) }
    }

    /** Toggles made before the Activity is recreated are still saved when the restored dialog closes. */
    @Test fun editsSurviveActivityRecreation() {
        val edits = mutableListOf<List<HeaderShortcut>?>()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            WhiteNoiseTheme {
                HeaderShortcutsEditor.Editor(
                    ScopedSettingEditRequest(
                        explicit = listOf(HeaderShortcut.Search),
                        parent = ResolvedSetting(emptyList<HeaderShortcut>(), SettingSource.Factory, null),
                        onDismiss = {},
                        onSelect = { edits += it },
                    ),
                )
            }
        }
        rule.onNodeWithTag("chatHeader.search").performClick()

        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithTag("chatHeader.search").assertIsOff()
        rule.onNodeWithText(context.getString(R.string.done)).performClick()

        rule.runOnIdle { assertEquals(listOf(emptyList<HeaderShortcut>()), edits) }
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
