package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A late history result must not move the next setting by an entire row on one frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SharedContentHubMotionTest {
    @get:Rule val rule = createComposeRule()
    private val categories = mutableStateOf<Set<AttachmentCategoryFfi>?>(null)
    private var opened: SharedContentCategory? = null

    /** A visible member row, the optional category and the following settings section. */
    private fun mount(animate: Boolean) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides animate) {
                    Column {
                        SettingsGroup {
                            row("members") { Box(Modifier.size(48.dp)) }
                            sharedContentHubRow(emptySharedMediaTiles(), categories.value) { opened = it }
                        }
                        Box(Modifier.size(32.dp).testTag("next"))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    /** Track the following section in window pixels, independent of screen density. */
    private fun top() =
        rule
            .onNodeWithTag("next")
            .fetchSemanticsNode()
            .boundsInRoot.top

    /** Simulate the asynchronous completion of the history query. */
    private fun reveal() {
        rule.runOnIdle { categories.value = setOf(AttachmentCategoryFfi.FILE) }
        rule.mainClock.advanceTimeByFrame()
    }

    /** The next section must travel monotonically while the new content becomes actionable. */
    @Test
    fun populatedHistoryGrowsTheRowBeforeTheNextSection() {
        mount(animate = true)
        val start = top()
        reveal()
        val positions =
            List(15) {
                rule.mainClock.advanceTimeByFrame()
                top()
            }
        assertTrue(positions.zipWithNext().all { (a, b) -> b >= a })
        assertTrue(positions.distinct().size > 4)
        assertTrue(positions.first() < (start + positions.last()) / 2)
        rule.onNodeWithTag("chat_info.shared_media").performClick()
        assertEquals(SharedContentCategory.Documents, opened)
        rule.runOnIdle { categories.value = emptySet() }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("chat_info.shared_media").assertDoesNotExist()
        assertEquals(start, top(), 0f)
    }

    /** The first published frame is final with system animations disabled. */
    @Test
    fun reducedMotionDoesNotDelayTheNewRow() {
        mount(animate = false)
        val start = top()
        reveal()
        val settled = top()
        assertTrue(settled > start)
        rule.mainClock.advanceTimeBy(240)
        assertEquals(settled, top(), 0f)
    }
}
