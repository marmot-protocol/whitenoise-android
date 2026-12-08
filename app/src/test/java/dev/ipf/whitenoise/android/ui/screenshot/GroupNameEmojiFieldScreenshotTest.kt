package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.common.GroupNameEmojiField
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class GroupNameEmojiFieldScreenshotTest : ShotsComposeTest() {
    @Test fun newGroupNameLeadingEmojiActionLight() {
        render(
            label = "Group name",
            value = "New community",
            pickerOpen = false,
            darkTheme = false,
        )
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/new_group_name_emoji_action_light.png")
    }

    @Test fun editGroupNameLeadingEmojiActionSelectedDark() {
        render(
            label = "Group name",
            value = "Marmot team 😀",
            pickerOpen = true,
            darkTheme = true,
        )
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/edit_group_name_emoji_action_selected_dark.png")
    }

    @Test fun newGroupNameLeadingEmojiActionRtl() {
        render(
            label = "Group name",
            value = "New community",
            pickerOpen = false,
            darkTheme = false,
            layoutDirection = LayoutDirection.Rtl,
        )
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/new_group_name_emoji_action_rtl.png")
    }

    /** The leading emoji action keeps its hit target and label at 200 % font scale. */
    @Test fun editGroupNameLeadingEmojiActionSelectedLargeFont() {
        render(
            label = "Group name",
            value = "Marmot team 😀",
            pickerOpen = true,
            darkTheme = true,
            fontScale = 2f,
        )
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/edit_group_name_emoji_action_selected_large_font.png")
    }

    private fun render(
        label: String,
        value: String,
        pickerOpen: Boolean,
        darkTheme: Boolean,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = darkTheme, fontScale = fontScale, layoutDirection = layoutDirection) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    GroupNameEmojiField(
                        state = rememberTextFieldState(value),
                        label = label,
                        emojiPickerOpen = pickerOpen,
                        onEmojiPickerClick = {},
                        enabled = true,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }

    private companion object {
        const val TAG = "group-name-emoji-field"
    }
}
