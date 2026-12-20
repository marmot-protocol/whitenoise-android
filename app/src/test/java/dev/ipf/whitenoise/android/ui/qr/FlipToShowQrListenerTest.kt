package dev.ipf.whitenoise.android.ui.qr

import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import kotlin.math.cos
import kotlin.math.sin

/** The app listener uses a foreground app window, opens once per flip and rearms only from upright. */
@RunWith(RobolectricTestRunner::class)
class FlipToShowQrListenerTest {
    @get:Rule val rule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gravity: Sensor = ShadowSensor.newInstance(Sensor.TYPE_GRAVITY)
    private val accelerometer: Sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
    private val host = TestHost()
    private var listenerContext by mutableStateOf<Context?>(null)
    private var active by mutableStateOf(true)
    private var owner by mutableStateOf("alice")
    private var focused by mutableStateOf(true)
    private var otherAppWindowFocused by mutableStateOf(false)
    private val window =
        object : WindowInfo {
            override val isWindowFocused: Boolean get() = focused
        }
    private var opens = 0
    private var nowMillis = 1_000L

    @Before fun setUp() {
        shadowOf(sensors).addSensor(gravity)
        host.registry.currentState = Lifecycle.State.RESUMED
        rule.setContent {
            val activeContext = listenerContext ?: LocalContext.current
            CompositionLocalProvider(
                LocalContext provides activeContext,
                LocalLifecycleOwner provides host,
                LocalWindowInfo provides window,
            ) {
                FlipToShowQrListener(
                    active = { active },
                    owner = { owner },
                    onFlip = { opens++ },
                    hasOtherFocusedAppWindow = { otherAppWindowFocused },
                )
            }
        }
        rule.waitForIdle()
    }

    @Test fun deliberateFlipOpensOnceAndRearmsOnlyFromUpright() {
        assertTrue(listening())
        flip()
        assertEquals(1, opens)
        hold(180f, 1_000)
        assertEquals(1, opens)
        flip()
        assertEquals(2, opens)
    }

    @Test fun startingInvertedOrSwitchingAccountsNeedsAnUprightStart() {
        hold(180f, 1_000)
        assertEquals(0, opens)
        tilt(20f, 160f, 400)
        rule.runOnIdle { owner = "bob" }
        rule.waitForIdle()
        hold(180f, 800)
        assertEquals("account switch dropped the half-finished flip", 0, opens)
        flip()
        assertEquals(1, opens)
    }

    @Test fun inactiveOrPausedHostsStopListening() {
        rule.runOnIdle { active = false }
        rule.waitForIdle()
        assertFalse(listening())
        rule.runOnIdle { active = true }
        rule.waitForIdle()
        assertTrue(listening())
        rule.runOnIdle { host.registry.currentState = Lifecycle.State.STARTED }
        rule.waitForIdle()
        assertFalse(listening())
        // Resume while still inverted: the new registration ignores the held pose.
        rule.runOnIdle { host.registry.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        hold(180f, 800)
        assertEquals(0, opens)
        flip()
        assertEquals(1, opens)
    }

    @Test fun aQuickSwitchDropsTheFlipBeforeTheNextFrame() {
        hold(20f, 300)
        tilt(20f, 180f, 480)
        val delivered =
            rule.runOnIdle {
                active = false // The shell closes its gesture gate as soon as the switch starts.
                repeat(10) { sendNow(180f) }
                opens
            }
        assertEquals(0, delivered)
    }

    @Test fun anOwnerChangeDropsTheFlipBeforeTheNextFrame() {
        hold(20f, 300)
        tilt(20f, 180f, 480)
        val delivered =
            rule.runOnIdle {
                owner = "bob"
                repeat(10) { sendNow(180f) }
                opens
            }
        assertEquals(0, delivered)
        rule.waitForIdle()
        hold(180f, 800)
        assertEquals(0, opens)
        flip()
        assertEquals(1, opens)
    }

    @Test fun aSystemDialogOrShadeDropsAnInterruptedFlip() {
        hold(20f, 300)
        tilt(20f, 160f, 400)
        rule.runOnIdle { focused = false }
        rule.runOnIdle { focused = true }
        rule.waitForIdle()
        hold(180f, 800)
        assertEquals("the flip interrupted by the overlay must not finish", 0, opens)
        flip()
        assertEquals(1, opens)
    }

    @Test fun aFocusedAppDialogCanOpenTheQr() {
        rule.runOnIdle {
            focused = false
            otherAppWindowFocused = true
        }
        flip()
        assertEquals(1, opens)
    }

    @Test fun losingFocusBeforeTheNextFrameStillDropsTheFlip() {
        hold(20f, 300)
        tilt(20f, 180f, 480)
        // The shade takes focus while the dwell runs; samples arrive before Compose re-keys the listener.
        val delivered =
            rule.runOnIdle {
                focused = false
                repeat(10) { sendNow(180f) }
                opens
            }
        assertEquals(0, delivered)
        rule.runOnIdle { focused = true }
        rule.waitForIdle()
        hold(180f, 800)
        assertEquals(0, opens)
    }

    @Test fun lockedDeviceNeverOpens() {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setKeyguardLocked(true)
        flip()
        assertEquals(0, opens)
    }

    @Test fun phonesWithNoSupportedMotionSensorKeepOnlyTheManualRoute() {
        rule.runOnIdle { active = false }
        rule.waitForIdle()
        shadowOf(sensors).removeSensor(gravity)
        resetFlipToShowQrSensorCacheForTest()
        assertFalse(context.hasFlipToShowQrSensor())
        rule.runOnIdle { active = true }
        rule.waitForIdle()
        assertFalse(listening())
    }

    @Test fun theAccelerometerOpensTheQrWhenGravityIsUnavailable() {
        rule.runOnIdle { active = false }
        rule.waitForIdle()
        shadowOf(sensors).removeSensor(gravity)
        shadowOf(sensors).addSensor(accelerometer)
        resetFlipToShowQrSensorCacheForTest()
        assertTrue(context.hasFlipToShowQrSensor())
        rule.runOnIdle { active = true }
        rule.waitForIdle()
        assertTrue(listening())
        hold(20f, 400, sensor = accelerometer)
        tilt(20f, 180f, 480, sensor = accelerometer)
        hold(180f, 440, sensor = accelerometer)
        assertEquals(1, opens)
    }

    /** An Activity-scoped context resolves SensorManager via applicationContext and shares the static cache. */
    @Test fun activityContextResolvesSensorsViaApplicationContextAndSharesCache() {
        rule.runOnIdle { active = false }
        rule.waitForIdle()
        resetFlipToShowQrSensorCacheForTest()
        var activitySensorLookups = 0
        val activityContext =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = context.applicationContext

                override fun getSystemService(name: String): Any? {
                    if (name == Context.SENSOR_SERVICE) {
                        activitySensorLookups++
                        error("FlipToShowQrListener must resolve SENSOR_SERVICE via applicationContext")
                    }
                    return super.getSystemService(name)
                }
            }
        assertEquals(null, activityContext.cachedFlipToShowQrSensorSupport())
        assertTrue(activityContext.applicationSensorManager() === sensors)
        rule.runOnIdle {
            listenerContext = activityContext
            active = true
        }
        rule.waitForIdle()
        assertEquals(0, activitySensorLookups)
        assertTrue(listening())
        assertEquals(true, activityContext.cachedFlipToShowQrSensorSupport())
    }

    private fun listening(): Boolean = shadowOf(sensors).listeners.isNotEmpty()

    private fun flip() {
        hold(20f, 300)
        tilt(20f, 180f, 480)
        hold(180f, 400)
        tilt(180f, 20f, 480)
    }

    private fun hold(
        pitch: Float,
        millis: Long,
        sensor: Sensor = gravity,
    ) = repeat((millis / STEP).toInt()) { send(pitch, sensor) }

    private fun tilt(
        from: Float,
        to: Float,
        millis: Long,
        sensor: Sensor = gravity,
    ) {
        val steps = (millis / STEP).toInt()
        for (i in 1..steps) send(from + (to - from) * i / steps, sensor)
    }

    private fun send(
        pitch: Float,
        sensor: Sensor,
    ) = rule.runOnIdle { sendNow(pitch, sensor) }

    /** Delivers one sample immediately, without letting Compose recompose first. */
    private fun sendNow(
        pitch: Float,
        sensor: Sensor = gravity,
    ) {
        val radians = Math.toRadians(pitch.toDouble())
        val values = floatArrayOf(0f, (G * cos(radians)).toFloat(), (G * sin(radians)).toFloat())
        val event =
            SensorEventBuilder
                .newBuilder()
                .setSensor(sensor)
                .setValues(values)
                .setTimestamp(nowMillis * 1_000_000L)
                .build()
        shadowOf(sensors).sendSensorEventToListeners(event)
        nowMillis += STEP
    }

    private class TestHost : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private companion object {
        const val STEP = 40L
        const val G = 9.81
    }
}
