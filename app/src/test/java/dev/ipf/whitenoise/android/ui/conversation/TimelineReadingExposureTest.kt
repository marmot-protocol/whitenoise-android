package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row's accessibility exposure follows both its own moves and moves of the clear reading band. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TimelineReadingExposureTest {
    @get:Rule val rule = createComposeRule()
    private var bandHeight by mutableIntStateOf(400)
    private var rowTop by mutableIntStateOf(100)

    /** A band that moves without placing the row must not leave a stale exposure for the row's next move. */
    @Test
    fun rowExposureFollowsTheRowAfterTheBandMoves() {
        render()
        rule.onNodeWithTag(ROW_TAG).assertExists()
        // The band shrinks above the row, which stays where it is.
        bandHeight = 80
        rule.waitForIdle()
        rule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
        // The row moves back inside the band without the band changing again.
        rowTop = 20
        rule.waitForIdle()
        rule.onNodeWithTag(ROW_TAG).assertExists()
        // The mirror case: a hidden row that the band grows over, then the row leaves the band.
        rowTop = 200
        rule.waitForIdle()
        rule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
        bandHeight = 300
        rule.waitForIdle()
        rule.onNodeWithTag(ROW_TAG).assertExists()
        rowTop = 320
        rule.waitForIdle()
        rule.onNodeWithTag(ROW_TAG).assertDoesNotExist()
    }

    private fun render() {
        rule.setContent {
            val list = rememberLazyListState()
            val viewport = remember(list) { ConversationTimelineViewport(list) }
            Box(Modifier.size(320.dp, 480.dp)) {
                LazyColumn(
                    state = list,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(bandHeight.dp)
                            .onGloballyPositioned(viewport::onPaintViewportMeasured),
                ) {
                    item { Spacer(Modifier.height(1.dp)) }
                }
                Box(
                    Modifier
                        .offset { IntOffset(0, rowTop.dp.roundToPx()) }
                        .fillMaxWidth()
                        .height(40.dp)
                        .timelineReadingExposure(viewport),
                ) {
                    Text("Message", Modifier.testTag(ROW_TAG))
                }
            }
        }
        rule.waitForIdle()
    }
}

private const val ROW_TAG = "exposure-row"
