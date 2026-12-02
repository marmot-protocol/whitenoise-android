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
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.withGroupReviewActorNpub
import org.junit.Assert.assertTrue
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
            val forwardPitches = List(8) { 70.0 } + List(10) { 71.0 + it * 6 } + List(7) { 125.0 }
            sendPitches(sensors, gravity, forwardPitches, roll = 36.0)
            assertQrFacing(context, inverted = true)
            sendPitches(sensors, gravity, listOf(108.0, 94.0, 89.0, 87.0), roll = 36.0)
            assertQrFacing(context, inverted = true)
            sendPitches(sensors, gravity, listOf(75.0, 72.0, 70.0), roll = 36.0)
            assertQrFacing(context, inverted = false)
            tapBackWithin(context, "share_connect.screen")
            rule.onNodeWithTag("share_connect.screen").assertDoesNotExist()
            rule.onNodeWithTag("welcome.search").assertIsDisplayed()

            rule.onNodeWithTag("welcome.search").performClick()
            flip(sensors, gravity)
            verifyAndDismissQr(context)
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
            verifyAndDismissQr(context)
            flip(sensors, gravity)
            assertInvertedShareMenu(context)
        }
    }

    private fun flip(
        sensors: SensorManager,
        gravity: Sensor,
    ) = sendPitches(
        sensors,
        gravity,
        List(8) { 20.0 } + List(12) { 20.0 + (it + 1) * 160.0 / 12 } + List(11) { 180.0 },
    )

    private fun sendPitches(
        sensors: SensorManager,
        gravity: Sensor,
        pitches: List<Double>,
        roll: Double = 0.0,
    ) {
        rule.runOnIdle {
            val wristRoll = Math.toRadians(roll)
            val sideways = (9.81 * sin(wristRoll)).toFloat()
            val pitchGravity = 9.81 * cos(wristRoll)
            for (pitch in pitches) {
                val radians = Math.toRadians(pitch)
                val vertical = (pitchGravity * cos(radians)).toFloat()
                val forward = (pitchGravity * sin(radians)).toFloat()
                val vector = floatArrayOf(sideways, vertical, forward)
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
        val back = hasContentDescription(context.getString(R.string.back))
        rule.onNode(back and hasAnyAncestor(hasTestTag("share_connect.screen"))).performTouchInput { click() }
        rule.onNodeWithTag("share_connect.screen").assertDoesNotExist()
    }

    private fun assertQrFacing(
        context: Context,
        inverted: Boolean,
    ) {
        val qr =
            rule
                .onNodeWithTag("share_connect.qr_surface")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val header =
            rule
                .onNodeWithText(context.getString(R.string.share_and_connect))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val username =
            rule
                .onNodeWithTag("share_connect.profile_name")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        if (inverted) {
            assertTrue(qr.center.y < username.center.y && username.center.y < header.center.y)
        } else {
            assertTrue(header.center.y < username.center.y && username.center.y < qr.center.y)
        }
    }

    private fun assertInvertedShareMenu(context: Context) {
        rule.onNodeWithTag("share_connect.share").performTouchInput { click() }
        val url =
            rule
                .onNodeWithText(context.getString(R.string.share_profile_url))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val picture =
            rule
                .onNodeWithText(context.getString(R.string.share_profile_picture))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue(picture.center.y < url.center.y)
    }

    private fun tapBackWithin(
        context: Context,
        screenTag: String,
    ) {
        val back = hasContentDescription(context.getString(R.string.back))
        rule.onNode(back and hasAnyAncestor(hasTestTag(screenTag))).performClick()
    }
}
