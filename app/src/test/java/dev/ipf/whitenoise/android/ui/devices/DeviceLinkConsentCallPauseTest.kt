package dev.ipf.whitenoise.android.ui.devices

import android.media.AudioManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit

/** The approving device's pause for someone on a call starts when the consent page appears (#6219). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w360dp-h2400dp-mdpi")
class DeviceLinkConsentCallPauseTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /**
     * On a call, a request held in competing requests past the pause still keeps "The new device is with me" disabled
     * once it moves to comparison, because the pause counts from when the consent page appears.
     */
    @Test
    fun theCallPauseStartsWhenTheConsentPageAppears() {
        composeRule.activity.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        val state = mutableStateOf<DeviceLinkPromptStateFfi>(DeviceLinkPromptStateFfi.CompetingRequests)
        composeRule.setContent {
            WhiteNoiseTheme {
                DeviceLinkConsentGate(
                    prompt = DeviceLinkPromptFfi("prompt-1", null, 1u, state.value),
                    profile = DeviceLinkConsentProfile("Work", "work", null),
                    stillCurrent = { true },
                    onClose = {},
                    onReport = {},
                ) { Text("Comparison") }
            }
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle { ShadowSystemClock.advanceBy(CALL_PAUSE_SECONDS + 1, TimeUnit.SECONDS) }
        composeRule.runOnIdle { state.value = DeviceLinkPromptStateFfi.Comparing(fixtureCode()) }

        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsNotEnabled()
    }

    private companion object {
        /** SET-079's pause before someone on a call can say the new device is with them. */
        const val CALL_PAUSE_SECONDS = 10L
    }
}
