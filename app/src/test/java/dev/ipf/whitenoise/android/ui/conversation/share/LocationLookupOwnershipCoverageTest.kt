package dev.ipf.whitenoise.android.ui.conversation.share

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The location picker moves the map only through [LocationLookupOwner]: a manual drag, pinch or pan
 * retires the outstanding lookup, and an explicit locate stops earlier motion before it starts (#3719).
 */
class LocationLookupOwnershipCoverageTest {
    private val picker = appModuleSource("$SHARE/LocationPickerScreen.kt")

    /** A manual pan retires the lookup before it records the user's selection. */
    @Test
    fun manualPanRetiresTheOutstandingLookup() {
        val onUserPan = picker.functionBody("onUserPan")
        assertTrue("a manual pan must retire the lookup", "lookups.retire()" in onUserPan)
        assertTrue(
            "the lookup is retired before the manual selection is recorded",
            onUserPan.indexOf("lookups.retire()") < onUserPan.indexOf("selectedCenter ="),
        )
        val map = appModuleSource("$SHARE/PickerMap.kt").functionBody("PickerMap")
        assertTrue("only a user gesture counts as a manual pan", "REASON_API_GESTURE" in map)
    }

    /**
     * A drag or pinch retires the lookup from MapLibre's synchronous gesture callbacks, so a lookup
     * finishing before the first camera callback cannot move the map away from the user's pan.
     */
    @Test
    fun gestureStartRetiresTheLookupBeforeCameraCallbacks() {
        assertTrue("gesture start retires the lookup", "lookups.retire()" in picker.functionBody("onGestureStart"))
        val map = appModuleSource("$SHARE/PickerMap.kt").functionBody("PickerMap")
        assertTrue("drags report their start", "addOnMoveListener(" in map)
        assertTrue("pinches report their start", "addOnScaleListener(" in map)
    }

    /** A locate moves the camera instantly, so a tap cannot stop it short of the shown location. */
    @Test
    fun locateMovesTheCameraWithoutAnimation() {
        val controller = appModuleSource("$SHARE/PickerMap.kt")
        assertTrue("locate uses an instant move", "moveCamera(" in controller.functionBody("moveTo"))
        assertFalse("no animated camera move remains", "animateCamera(" in controller)
    }

    /** An explicit locate ends any fling or animation, then publishes only through the owner. */
    @Test
    fun explicitLocateStopsEarlierMotionAndPublishesThroughTheOwner() {
        val locate = picker.functionBody("centerOnCurrent")
        val start = locate.indexOf("lookups.start(")
        assertTrue("locate goes through the owner", start >= 0)
        assertTrue(
            "a fling or animation cannot retire the new request",
            locate.indexOf("camera.stopMotion()") in 0 until start,
        )
        val controller = appModuleSource("$SHARE/PickerMap.kt").functionBody("stopMotion")
        assertTrue("stopping motion cancels every camera transition", "cancelTransitions()" in controller)
        assertFalse("no lookup is launched outside the owner", "scope.launch" in picker)
    }

    private companion object {
        const val SHARE = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/share"
    }
}
