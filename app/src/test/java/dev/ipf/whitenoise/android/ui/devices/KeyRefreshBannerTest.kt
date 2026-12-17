package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The chat-list warning gives the user a direct route to the active profile's Devices screen. */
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

    /** The entire message and the action fit a narrow phone. */
    @Test
    fun opensDevices() {
        var opened = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true) { KeyRefreshBanner { opened++ } }
        }
        composeRule.onNodeWithText("Invitation key refresh overdue").assertIsDisplayed()
        val notice = composeRule.onNodeWithTag("devices.key_refresh_notice")
        notice.captureRoboImage("src/test/snapshots/key_refresh_overdue.png")
        composeRule.onNodeWithText("Open Devices").assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }
}
