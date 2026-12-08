package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.conversation.UNREAD_MESSAGES_DIVIDER_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.conversation.UnreadMessagesDivider
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class UnreadMessagesDividerScreenshotTest : ShotsComposeV2Test() {
    @Test fun unreadDividerHasPrototypeGapsInLightLtr() {
        render(darkTheme = false, rtl = false, fontScale = 1f)
        assertPrototypeGaps()
        composeRule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/unread_divider_light_ltr.png")
    }

    @Test fun unreadDividerHasPrototypeGapsInDarkLargeRtl() {
        render(darkTheme = true, rtl = true, fontScale = 1.6f)
        assertPrototypeGaps()
        composeRule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/unread_divider_dark_large_rtl.png")
    }

    /** The divider alone owns the inset before its first unread row. */
    @Test fun firstUnreadRowKeepsTheDividerInterval() {
        renderWithCompactRow()
        val divider = composeRule.onNodeWithTag(UNREAD_MESSAGES_DIVIDER_CONTENT_TAG).fetchSemanticsNode().boundsInRoot
        val unread = composeRule.onNodeWithTag(UNREAD_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(18f, unread.top - divider.bottom, 1f)
    }

    /** Mounts the divider above the compact row without a second spacing owner. */
    private fun renderWithCompactRow() {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(modifier = Modifier.width(360.dp).height(180.dp).testTag(ROOT_TAG)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = UNREAD_TAG) {
                            Column {
                                UnreadMessagesDivider(count = 5)
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .testTag(UNREAD_TAG),
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun assertPrototypeGaps() {
        val older = composeRule.onNodeWithTag(OLDER_TAG).fetchSemanticsNode().boundsInRoot
        val divider = composeRule.onNodeWithTag(UNREAD_MESSAGES_DIVIDER_CONTENT_TAG).fetchSemanticsNode().boundsInRoot
        val unread = composeRule.onNodeWithTag(UNREAD_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(26f, divider.top - older.bottom, 1f)
        assertEquals(18f, unread.top - divider.bottom, 1f)
        composeRule.onNodeWithText("5 unread messages").assertExists()
    }

    private fun render(
        darkTheme: Boolean,
        rtl: Boolean,
        fontScale: Float,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = darkTheme,
                fontScale = fontScale,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(modifier = Modifier.width(360.dp).height(180.dp).testTag(ROOT_TAG)) {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = OLDER_TAG) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .testTag(OLDER_TAG),
                            )
                        }
                        item(key = UNREAD_TAG) {
                            Column {
                                UnreadMessagesDivider(count = 5)
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .testTag(UNREAD_TAG),
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val ROOT_TAG = "unread-divider-root"
        const val OLDER_TAG = "unread-divider-older-message"
        const val UNREAD_TAG = "unread-divider-first-unread-message"
    }
}
