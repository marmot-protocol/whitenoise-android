package dev.ipf.whitenoise.android.ui.conversation.share

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The map moves only through [LocationLookupOwner]; manual motion retires the lookup (#3719), and only a
 * lookup that ends by itself without a position reports that it found nothing (#5962).
 */
@OptIn(ExperimentalCoroutinesApi::class)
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

    /** Any map touch retires the lookup before MapLibre sees it. */
    @Test
    fun gestureStartRetiresTheLookupBeforeCameraCallbacks() {
        assertTrue("gesture start retires the lookup", "lookups.retire()" in picker.functionBody("onGestureStart"))
        val map = appModuleSource("$SHARE/PickerMap.kt").functionBody("PickerMap")
        assertTrue("every touch reports its start", "onTouchStart { currentOnGestureStart() }" in map)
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

    /** A null or failed lookup reports NotFound until the user moves the map or tries again. */
    @Test
    fun lookupWithoutAPositionReportsNotFoundUntilReplaced() =
        runTest {
            val owner = LocationLookupOwner(this)

            owner.start(lookup = { null }, publish = {})
            runCurrent()
            assertEquals(LocationLookupState.NotFound, owner.state)

            owner.retire()
            assertEquals(LocationLookupState.Idle, owner.state)

            owner.start(lookup = { throw SecurityException("permission revoked") }, publish = {})
            runCurrent()
            assertEquals(LocationLookupState.NotFound, owner.state)

            owner.start(lookup = { SharedLocation(1.0, 2.0, null) }, publish = {})
            assertEquals(LocationLookupState.Locating, owner.state)
            runCurrent()
            assertEquals(LocationLookupState.Idle, owner.state)
        }

    /** A lookup retired by a touch reports nothing, even when its provider later answers without a position. */
    @Test
    fun retiredLookupNeverReportsNotFound() =
        runTest {
            val reply = CompletableDeferred<SharedLocation?>()
            val owner = LocationLookupOwner(this)

            owner.start(lookup = { withContext(NonCancellable) { reply.await() } }, publish = {})
            runCurrent()
            owner.retire()
            reply.complete(null)
            runCurrent()

            assertEquals(LocationLookupState.Idle, owner.state)
        }

    private companion object {
        const val SHARE = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/share"
    }
}
