package dev.ipf.whitenoise.android.ui.conversation.share

import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val MAP = "map"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PickerMapTouchStartTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val events = mutableListOf<String>()

    private fun showMap() {
        composeRule.setContent {
            AndroidView(
                factory = { context ->
                    View(context).apply {
                        setOnTouchListener { _, event ->
                            if (event.actionMasked == MotionEvent.ACTION_DOWN) events += "view-down"
                            true
                        }
                    }
                },
                modifier = Modifier.fillMaxSize().testTag(MAP).onTouchStart { events += "touch-start" },
            )
        }
    }

    /** Each tap of a double-tap zoom reaches the picker before the map view handles it. */
    @Test
    fun doubleTapReportsEachTouchBeforeTheMapView() {
        showMap()
        composeRule.onNodeWithTag(MAP).performTouchInput { doubleClick() }
        composeRule.waitForIdle()
        assertEquals(listOf("touch-start", "view-down", "touch-start", "view-down"), events)
    }

    /** A drag reaches the picker before the map view starts moving the camera. */
    @Test
    fun dragReportsItsTouchBeforeTheMapView() {
        showMap()
        composeRule.onNodeWithTag(MAP).performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        assertEquals(listOf("touch-start", "view-down"), events)
    }

    /** A pinch reports its start once, before the map view sees the first finger. */
    @Test
    fun pinchReportsOneStartBeforeTheMapView() {
        showMap()
        composeRule.onNodeWithTag(MAP).performTouchInput {
            val near = Offset(10f, 0f)
            val far = Offset(80f, 0f)
            pinch(center - near, center - far, center + near, center + far)
        }
        composeRule.waitForIdle()
        assertEquals(listOf("touch-start", "view-down"), events)
    }
}
