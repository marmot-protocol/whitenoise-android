package dev.ipf.whitenoise.android.ui.qr

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlipToShowQrOrientationTest {
    @Test fun gravityKeepsTheLastReadableDirectionNearHorizontal() {
        val sharing = FlipToShowQrOrientation(inverted = true, displayRotation = Surface.ROTATION_0)
        assertTrue(sharing.update(0.1f, Surface.ROTATION_0).inverted)

        val reading = sharing.update(0.2f, Surface.ROTATION_0)
        assertFalse(reading.update(-0.1f, Surface.ROTATION_0).inverted)
        assertTrue(reading.update(-0.4f, Surface.ROTATION_0).inverted)
    }

    @Test fun compensatesForRotationAlreadyAppliedByTheDisplay() {
        val sharing = FlipToShowQrOrientation(inverted = true, displayRotation = Surface.ROTATION_0)
        assertEquals(180, sharing.rotation)
        assertEquals(90, sharing.update(-0.6f, Surface.ROTATION_90).rotation)
        assertEquals(0, sharing.update(-0.6f, Surface.ROTATION_180).rotation)
        assertEquals(270, sharing.update(-0.6f, Surface.ROTATION_270).rotation)
        assertEquals(180, sharing.update(0.6f, Surface.ROTATION_180).rotation)
        assertEquals(0, sharing.update(0.6f, Surface.ROTATION_0).rotation)
    }

    @Test fun aRolledReadingPoseTurnsTheQrBackUpright() {
        val sharing = FlipToShowQrOrientation(inverted = true, displayRotation = Surface.ROTATION_0)
        // A pitch of 75° with 44° of wrist roll puts about 0.186 g on the vertical axis.
        assertEquals(0, sharing.update(0.186f, Surface.ROTATION_0).rotation)
    }
}
