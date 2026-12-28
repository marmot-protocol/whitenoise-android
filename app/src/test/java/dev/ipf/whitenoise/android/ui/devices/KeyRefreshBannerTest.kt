package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The chat-list notice asks the user to keep White Noise open with no dead-end action button. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class KeyRefreshBannerTest : ShotsComposeTest() {
    /** A change re-reads the native flag, including when the user repairs from the Devices window. */
    @Test
    fun clearsOnRefresh() =
        runTest {
            val shown = mutableListOf<Boolean>()
            val event = MarmotEventFfi.KeyPackageRefreshOverdueChanged("id", "personal")
            observeKeyRefresh(
                currentOwner = { true },
                read = { shown.isEmpty() },
                next = { event.takeIf { shown.size == 1 } },
                publish = { shown += it },
            )
            assertEquals(listOf(true, false), shown)
        }

    /** Do not publish a late result for an outgoing account or replaced runtime. */
    @Test
    fun dropsLateReadAfterSwitch() =
        runTest {
            var active = true
            observeKeyRefresh(
                currentOwner = { active },
                read = {
                    active = false
                    true
                },
                next = null,
                publish = { error("published stale notice") },
            )
        }

    /** The informational notice fits a narrow phone and has no dead-end Open devices button. */
    @Test
    fun showsNoticeWithoutDeadEndButton() {
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) { KeyRefreshBanner() }
        }
        composeRule.onNodeWithText("Keep White Noise open and online").assertIsDisplayed()
        composeRule.onNodeWithText("Otherwise, new chats may stop reaching this device.").assertIsDisplayed()
        composeRule.onNodeWithText("Open devices").assertDoesNotExist()
        val notice = composeRule.onNodeWithTag("devices.key_refresh_notice")
        notice.captureRoboImage("src/test/snapshots/key_refresh_overdue.png")
    }
}
