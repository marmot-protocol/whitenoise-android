package dev.ipf.whitenoise.android.ui.conversation.share

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.geometry.LatLng
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The picker opens on a map the user can work with before any position is known (#5962). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PickerMapStartViewTest {
    /** The start view shows the world around a neutral point, not a street-level patch of ocean. */
    @Test
    fun opensOnAWideNeutralView() {
        val camera = pickerMapOptions(RuntimeEnvironment.getApplication()).camera

        assertEquals(LatLng(0.0, 0.0), camera.target)
        assertEquals(1.0, camera.zoom, 0.0)
    }
}
