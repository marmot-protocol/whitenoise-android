package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.ui.common.LocalScaffoldBodyInputBlocked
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
    private val pageOpening = mutableStateOf(false)
    private val linksLoading = mutableStateOf(false)
    private var opened: SharedContentCategory? = null

    /** A visible member row, the optional category and the following settings section. */
    private fun mount(animate: Boolean) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides animate,
                    LocalScaffoldBodyInputBlocked provides pageOpening,
                ) {
                    val tiles = emptySharedMediaTiles().copy(linkStatus = SharedLinkStatus(linksLoading.value, null))
                    val hub = rememberSharedContentHub(Unit, tiles, categories.value)
                    Column {
                        SettingsGroup {
                            row("members") { Box(Modifier.size(48.dp)) }
                            sharedContentHubRow(hub) { opened = it }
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

    /** Deliver the snapshot before advancing the paused clock to the first recomposed frame. */
    private fun publish(change: () -> Unit) {
        rule.runOnIdle {
            change()
            Snapshot.sendApplyNotifications()
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    private fun reveal() = publish { categories.value = setOf(AttachmentCategoryFfi.FILE) }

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
        publish { categories.value = emptySet() }
        rule.onNodeWithTag("chat_info.shared_media").assertDoesNotExist()
        assertEquals(start, top(), 0f)
    }

    /** A link search keeps the row only until it settles; a later search in the same chat does not bring it back. */
    @Test
    fun aLinkSearchKeepsTheRowButNeverStartsIt() {
        mount(animate = false)
        publish {
            categories.value = emptySet()
            linksLoading.value = true
        }
        rule.onNodeWithTag("chat_info.shared_media").assertDoesNotExist()
        publish { linksLoading.value = false }
        reveal()
        publish {
            categories.value = emptySet()
            linksLoading.value = true
        }
        rule.onNodeWithTag("chat_info.shared_media").performClick()
        assertEquals(SharedContentCategory.Links, opened)
        publish { linksLoading.value = false }
        rule.onNodeWithTag("chat_info.shared_media").assertDoesNotExist()
        publish { linksLoading.value = true }
        rule.onNodeWithTag("chat_info.shared_media").assertDoesNotExist()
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

    /** Returning to an overview with known content preserves its full height from the first frame. */
    @Test
    fun populatedOverviewStartsAtFullHeight() {
        categories.value = setOf(AttachmentCategoryFfi.FILE)
        mount(animate = true)
        val first = top()
        rule.mainClock.advanceTimeBy(240)
        assertEquals(first, top(), 0f)
        publish { categories.value = emptySet() }
        assertTrue(top() < first)
        reveal()
        assertEquals(first, top(), 0f)
    }

    /** The outer route owns its opening geometry, including an early result from history. */
    @Test
    fun historyDuringPageEntryDoesNotStartAnotherTransition() {
        pageOpening.value = true
        mount(animate = true)
        val start = top()
        reveal()
        val first = top()
        assertTrue(first > start)
        publish { pageOpening.value = false }
        rule.mainClock.advanceTimeBy(240)
        assertEquals(first, top(), 0f)
    }
}
