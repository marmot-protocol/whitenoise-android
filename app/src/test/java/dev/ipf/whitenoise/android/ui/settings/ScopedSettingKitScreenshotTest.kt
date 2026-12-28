package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.LONG_MESSAGE_COLLAPSE
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Visual baselines for the shared scoped-setting row states and Default picker, independent of any one setting. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ScopedSettingKitScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** Inherited rows show the value alone and rows set here name the override. */
    @Test
    fun rowsLight() {
        captureRows("scoped_setting_kit_rows_light", dark = false)
    }

    /** The same row states in the dark theme. */
    @Test
    fun rowsDark() {
        captureRows("scoped_setting_kit_rows_dark", dark = true)
    }

    /** Row states in a right-to-left locale at double font size, where labels and qualifiers can reflow. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun rowsRtlLargeFont() {
        captureRows("scoped_setting_kit_rows_rtl_large_font_light", dark = false, rtlLargeFont = true)
    }

    /** The picker gives the inherited option an explicit title and current value. */
    @Test
    fun dialogLight() {
        captureDialog("scoped_setting_kit_dialog_light", dark = false)
    }

    /** The picker in the dark theme. */
    @Test
    fun dialogDark() {
        captureDialog("scoped_setting_kit_dialog_dark", dark = true)
    }

    /** The picker in a right-to-left locale at double font size. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun dialogRtlLargeFont() {
        captureDialog("scoped_setting_kit_dialog_rtl_large_font_light", dark = false, rtlLargeFont = true)
    }

    /** Inline boolean switches and their in-row reset buttons in the light theme. */
    @Test
    fun booleanSwitchRowsLight() {
        captureBooleanSwitchRows("scoped_setting_kit_boolean_switches_light", dark = false)
    }

    /** Inline boolean switches and their in-row reset buttons on AMOLED dark surfaces. */
    @Test
    fun booleanSwitchRowsAmoledDark() {
        captureBooleanSwitchRows("scoped_setting_kit_boolean_switches_amoled_dark", dark = true, amoled = true)
    }

    /** Inline boolean switches and their in-row reset buttons in RTL at double font scale. */
    @Test
    @Config(qualifiers = "en-w320dp-h1600dp-mdpi")
    fun booleanSwitchRowsRtlLargeFont() {
        captureBooleanSwitchRows(
            "scoped_setting_kit_boolean_switches_rtl_large_font_light",
            dark = false,
            rtlLargeFont = true,
        )
    }

    /** Records the four row states as golden [name]. */
    private fun captureRows(
        name: String,
        dark: Boolean,
        rtlLargeFont: Boolean = false,
    ) {
        composeRule.setContent {
            KitTheme(dark, rtlLargeFont) {
                Column(
                    modifier =
                        Modifier
                            .testTag(ROWS_TAG)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ROW_STATES.forEach { state ->
                        SettingsGroup { scopedSettingRow(state, "row") {} }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ROWS_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Records the shared picker with an account parent as golden [name]. */
    private fun captureDialog(
        name: String,
        dark: Boolean,
        rtlLargeFont: Boolean = false,
    ) {
        composeRule.setContent {
            KitTheme(dark, rtlLargeFont) {
                ScopedChoiceDialog(
                    WIDE_GROUP_MESSAGES,
                    ScopedSettingEditRequest(
                        explicit = true,
                        parent = ResolvedSetting(false, SettingSource.Account, false),
                        onDismiss = {},
                        onSelect = {},
                        level = SettingLevel.Chat,
                    ),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Records inherited and overridden inline boolean switch states as golden [name]. */
    private fun captureBooleanSwitchRows(
        name: String,
        dark: Boolean,
        amoled: Boolean = false,
        rtlLargeFont: Boolean = false,
    ) {
        composeRule.setContent {
            KitTheme(dark, rtlLargeFont, amoled = amoled) {
                Column(
                    modifier =
                        Modifier
                            .testTag(ROWS_TAG)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SettingsGroup {
                        ACCOUNT_BOOLEAN_ROWS.forEach { state ->
                            scopedSettingRow(state, "account.${state.spec.key.id}") {}
                        }
                    }
                    SettingsGroup {
                        CHAT_BOOLEAN_ROWS.forEach { state ->
                            scopedSettingRow(state, "chat.${state.spec.key.id}") {}
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ROWS_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val ROWS_TAG = "scoped_setting_kit.rows"

        val ACCOUNT_BOOLEAN_ROWS =
            listOf(
                ScopedSettingRowState(
                    TTS_AUTO_READ,
                    "Off",
                    SettingSource.Device,
                    SettingLevel.Account,
                    setHere = false,
                    booleanState =
                        ScopedBooleanSwitchState(
                            checked = false,
                            parentValue = false,
                            onToggle = {},
                            onResetToDefault = {},
                        ),
                ),
                ScopedSettingRowState(
                    WIDE_GROUP_MESSAGES,
                    "On",
                    SettingSource.Account,
                    SettingLevel.Account,
                    setHere = true,
                    booleanState =
                        ScopedBooleanSwitchState(
                            checked = true,
                            parentValue = false,
                            customizedChats = 2,
                            onToggle = {},
                            onResetToDefault = {},
                        ),
                ),
            )

        val CHAT_BOOLEAN_ROWS =
            listOf(
                ScopedSettingRowState(
                    LONG_MESSAGE_COLLAPSE,
                    "Off",
                    SettingSource.Account,
                    SettingLevel.Chat,
                    setHere = false,
                    booleanState =
                        ScopedBooleanSwitchState(
                            checked = false,
                            parentValue = false,
                            onToggle = {},
                            onResetToDefault = {},
                        ),
                ),
                ScopedSettingRowState(
                    WIDE_GROUP_MESSAGES,
                    "Off",
                    SettingSource.Chat,
                    SettingLevel.Chat,
                    setHere = true,
                    booleanState =
                        ScopedBooleanSwitchState(
                            checked = false,
                            parentValue = true,
                            onToggle = {},
                            onResetToDefault = {},
                        ),
                ),
            )

        /** Account and chat rows showing inherited and explicitly set values. */
        val ROW_STATES =
            listOf(
                ScopedSettingRowState(
                    WIDE_GROUP_MESSAGES,
                    "On",
                    SettingSource.Device,
                    SettingLevel.Account,
                    setHere = false,
                ),
                ScopedSettingRowState(
                    WIDE_GROUP_MESSAGES,
                    "Off",
                    SettingSource.Account,
                    SettingLevel.Account,
                    setHere = true,
                ),
                ScopedSettingRowState(
                    WIDE_GROUP_MESSAGES,
                    "Off",
                    SettingSource.Account,
                    SettingLevel.Chat,
                    setHere = false,
                ),
                ScopedSettingRowState(WIDE_GROUP_MESSAGES, "On", SettingSource.Chat, SettingLevel.Chat, setHere = true),
            )
    }
}

/** The app theme, in right-to-left at double type when [rtlLargeFont] is set. */
@Suppress("FunctionNaming")
@Composable
private fun KitTheme(
    dark: Boolean,
    rtlLargeFont: Boolean,
    amoled: Boolean = false,
    content: @Composable () -> Unit,
) {
    val direction = if (rtlLargeFont) LayoutDirection.Rtl else LayoutDirection.Ltr
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtlLargeFont) 2f else 1f, content = content)
    }
}
