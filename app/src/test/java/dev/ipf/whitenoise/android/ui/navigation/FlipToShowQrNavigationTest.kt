package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h800dp-mdpi")
class FlipToShowQrNavigationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var timestampMillis = 1_000L

    @Test fun flipOpensFromTheEmptyListAndSettingsAndBackPreservesBoth() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gravity = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
        shadowOf(sensors).addSensor(gravity)
        val fixture = ReturnFixture(rowCount = 0)
        val app = fixture.appState.withGroupReviewActorNpub()
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(app, AppPhase.Ready)
        app.swipePreferences.setFlipToShowQr(true)
        val window =
            object : WindowInfo {
                override val isWindowFocused: Boolean get() = true
            }
        val shell = MountedContractShell(rule)
        shell.withMountedShell(
            width = mutableStateOf(360.dp),
            fixture = fixture,
            shell = { holder ->
                CompositionLocalProvider(LocalWindowInfo provides window) { MainShell(app, holder) }
            },
        ) { _, holder ->
            rule.onNodeWithTag("welcome.search").assertIsDisplayed()
            flip(sensors, gravity)
            verifyAndDismissQr(context)
            rule.onNodeWithTag("welcome.search").assertIsDisplayed()

            rule.onNodeWithTag("welcome.search").performClick()
            rule.onNodeWithText(context.getString(R.string.new_message_connect_qr)).performClick()
            rule.onNodeWithTag("share_connect.qr_surface").assertIsDisplayed()
            flip(sensors, gravity)
            rule.onAllNodesWithTag("share_connect.screen").assertCountEquals(1)
            verifyAndDismissQr(context)
            tapBackWithin(context, "new_message.screen")

            rule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.Gestures)) }
            shell.settle()
            rule.onNodeWithTag("gestures.pull_unread").assertIsDisplayed()
            flip(sensors, gravity)
            verifyAndDismissQr(context)
            rule.onNodeWithTag("gestures.pull_unread").assertIsDisplayed()

            rule.runOnIdle { holder.dispatchShellNav(ShellNavEvent.OpenSettings(SettingsDetail.ShareConnect)) }
            shell.settle()
            rule.onNodeWithTag("share_connect.qr_surface").assertIsDisplayed()
            flip(sensors, gravity)
            rule.onAllNodesWithTag("share_connect.screen").assertCountEquals(1)
        }
    }

    private fun flip(
        sensors: SensorManager,
        gravity: Sensor,
    ) {
        rule.runOnIdle {
            val pitches = List(8) { 20.0 } + List(12) { 20.0 + (it + 1) * 160.0 / 12 } + List(11) { 180.0 }
            for (pitch in pitches) {
                val radians = Math.toRadians(pitch)
                val vector = floatArrayOf(0f, (9.81 * cos(radians)).toFloat(), (9.81 * sin(radians)).toFloat())
                val event =
                    SensorEventBuilder
                        .newBuilder()
                        .setSensor(gravity)
                        .setValues(vector)
                        .setTimestamp(timestampMillis * 1_000_000L)
                        .build()
                shadowOf(sensors).sendSensorEventToListeners(event)
                timestampMillis += 40
            }
        }
    }

    private fun verifyAndDismissQr(context: Context) {
        rule.onNodeWithTag("share_connect.qr_surface").assertIsDisplayed()
        tapBackWithin(context, "share_connect.screen")
        rule.onNodeWithTag("share_connect.screen").assertDoesNotExist()
    }

    private fun tapBackWithin(
        context: Context,
        screenTag: String,
    ) {
        val back = hasContentDescription(context.getString(R.string.back))
        rule.onNode(back and hasAnyAncestor(hasTestTag(screenTag))).performClick()
    }
}
