package dev.ipf.whitenoise.android.ui.share

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The share picker's preview stays cheap however long the shared text is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h900dp-mdpi")
class ShareChatPickerPreviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A 75,000 character word is previewed from its beginning only (#6461). */
    @Test
    fun veryLongTextIsPreviewedFromItsBeginning() {
        composeRule.setContent { ShareChatPickerPreview(previewText = "x".repeat(75_000), attachmentCount = 0) }
        composeRule
            .onNodeWithText("x", substring = true)
            .assertTextEquals("x".repeat(SHARE_PREVIEW_MAX_CHARS))
    }

    /** Ordinary shared text is previewed unchanged. */
    @Test
    fun ordinaryTextIsPreviewedWhole() {
        composeRule.setContent { ShareChatPickerPreview(previewText = "shared text", attachmentCount = 0) }
        composeRule.onNodeWithText("shared text").assertExists()
    }
}
