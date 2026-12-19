package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.profile.ROBIN_ID
import dev.ipf.whitenoise.android.ui.profile.rememberMotionProfiles
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Follow a real profile action into the group picker using the offline profile fixture. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ProfileLaunchMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Check the captured source and initial member, open setup and unwind both group screens. */
    @Test
    fun measuredProfileGroupLaunchAndBack() {
        val foreground = ProfileGroupForegroundState()
        val scene = mount(foreground)
        val device = scene.device
        val open = By.res("profile.open")
        // The profile dialog has its own window, outside the activity’s resource ID semantics.
        val groups = scene.text(R.string.profile_groups_section)
        val start = scene.text(R.string.person_start_group)
        val picker = By.res("new_group.screen")
        val width = device.displayWidth
        val height = device.displayHeight
        scene.hold(open)
        scenario.scenario.traceMotionFrames("profile_group") { mark ->
            mark("profile")
            scene.tap(open)
            scene.hold(By.textContains(scene.string(R.string.person_profile_title)))
            for (step in 1..3) {
                if (device.hasObject(groups)) break
                mark("scroll$step")
                assertTrue(device.swipe(width / 2, height * 4 / 5, width / 2, height / 3, 32))
            }
            scene.hold(groups)
            mark("groups")
            scene.tap(groups)
            scene.hold(start)
            mark("start")
            scene.tap(start)
            scene.hold(picker)
            scenario.scenario.onActivity {
                val host = Rect(0f, 0f, width.toFloat(), height.toFloat())
                assertTrue(validProfileGroupOrigin(foreground.launchOrigin, host))
                assertEquals(ROBIN_ID, foreground.initialMember?.accountIdHex)
            }
            mark("setup")
            scene.tap(By.res("new_group.continue"))
            scene.hold(By.res("group_setup.screen"))
            mark("picker_back")
            device.pressBack()
            scene.hold(picker)
            mark("close")
            device.pressBack()
            scene.hold(open)
            scenario.scenario.onActivity {
                assertNull(foreground.initialMember)
                assertNull(foreground.launchOrigin)
            }
        }
    }

    /** Mounts the profile motion fixture with the real group foreground coordinator. */
    private fun mount(foreground: ProfileGroupForegroundState) =
        SettingsRecording(scenario) {
            val app = rememberMotionProfiles()
            ProfileGroupForegroundCoordinator(
                appState = app,
                conversationController = null,
                profileGroupForegroundState = foreground,
                secureWindowEnabled = null,
                profileSecurePolicy = SecureFlagPolicy.Inherit,
                onOpenConversation = { _, _, _ -> error("No conversation requested") },
                onGroupCreateSubmitted = { error("Do not create a group") },
                onDismissProfile = { app.clearPresentedProfile() },
                onClosePicker = {},
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Button(
                        onClick = { app.presentProfile(app.npubForDisplay(ROBIN_ID)) },
                        modifier = Modifier.testTag("profile.open"),
                    ) { Text("Robin") }
                }
            }
        }
}
