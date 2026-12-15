package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The long-press menu's first level and the More actions row that reveals the rest (#4077).
 *
 * Runs on Android 13, where the activity's Back reaches the overlay, so Back is exercised end to end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FocusedMessageActionDisclosureTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val clicks = mutableListOf<String>()
    private var dismissals = 0

    @Test
    fun firstLevelHidesTheRestUntilMoreActions() {
        render(first = listOf("Reply", "Copy", "Forward"), more = listOf("Select", "Info", "Delete"))
        listOf("Reply", "Copy", "Forward", "More actions").forEach { rule.onNodeWithText(it).assertExists() }
        listOf("Select", "Info", "Delete").forEach { rule.onNodeWithText(it).assertDoesNotExist() }
        rule
            .onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Common actions shown"))
        rule.onNodeWithText("More actions").performClick()
        rule.waitForIdle()
        rule
            .onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "All actions shown"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        listOf("Reply", "Copy", "Forward", "Select", "Info", "Delete", "Fewer actions").forEach {
            rule.onNodeWithText(it).assertExists()
        }
        assertEquals("the disclosure keeps the menu open", 0, dismissals)
        rule.onNodeWithText("Info").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf("Info"), clicks)
    }

    @Test
    fun backFromTheFullSetReturnsToTheFirstLevelBeforeClosing() {
        render(first = listOf("Reply", "Copy"), more = listOf("Select", "Info", "Delete"))
        rule.onNodeWithText("More actions").performClick()
        rule.waitForIdle()
        pressBack()
        rule.onNodeWithText("More actions").assertExists()
        rule.onNodeWithText("Info").assertDoesNotExist()
        assertEquals("Back first leaves the full set", 0, dismissals)
        pressBack()
        rule.mainClock.advanceTimeBy(1_000)
        rule.runOnIdle { assertEquals("a second Back closes the menu", 1, dismissals) }
    }

    /** The last two 60 Hz frames previously contained over half the travel. */
    @Test
    fun collapsingDisclosureDeceleratesIntoTheVisibleFirstLevel() {
        val duration = dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
        val samples = (0 until duration step 16).map { DisclosureResizeEasing.transform(it.toFloat() / duration) } + 1f
        val steps = samples.zipWithNext { a, b -> b - a }
        assertTrue(steps.all { it in 0f..0.12f })
        assertTrue(steps.takeLast(2).sum() < 0.05f)
    }

    /** The measured panel must keep showing rows during collapse, even when interrupted by another tap. */
    @Test
    fun collapsingRowsStayAboveTheDisclosureAndCanReopenMidFlight() {
        renderGrid(animated = true)
        val compact = disclosureBounds()
        rule.onNodeWithText("More actions").performClick()
        rule.waitForIdle()
        val full = disclosureBounds()
        assertTrue(full.left < compact.left)
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Fewer actions").performClick()
            rule.mainClock.advanceTimeBy(128)
            val closing = disclosureBounds()
            assertTrue(closing.top > compact.top && closing.top < full.top)
            val row = rule.onNodeWithText("Select", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(row.fetchSemanticsNode().boundsInRoot.bottom <= closing.top)
            rule.onNodeWithText("Select").assertDoesNotExist()
            // Activate the moving button itself. Its text and hit bounds change on the next layout.
            rule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG).performSemanticsAction(SemanticsActions.OnClick)
            rule.runOnIdle { Snapshot.sendApplyNotifications() }

            // The old curve can advance on the frame that retargets it. Follow the turn through
            // the first half of opening, including the frame that starts the new animation at rest.
            val tops =
                List(9) {
                    rule.mainClock.advanceTimeByFrame()
                    rule.waitForIdle()
                    disclosureBounds().top
                }
            rule.onNodeWithText("Fewer actions").assertIsDisplayed()
            assertTrue("Reversal crossed an endpoint: $tops", tops.all { it > compact.top && it < full.top })
            assertTrue("Did not reopen past ${closing.top}: $tops", tops.last() > closing.top)
            val returning = tops.drop(tops.indexOf(tops.min()))
            assertTrue("Reopening reversed again: $tops", returning.zipWithNext().all { (a, b) -> b >= a })
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.waitForIdle()
        assertEquals(full, disclosureBounds())
        rule.onNodeWithText("Delete").assertIsDisplayed()
    }

    @Test
    fun disabledAnimationsChangeSlotsWithoutIntermediateFrames() {
        renderGrid(animated = false)
        val compact = disclosureBounds()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("More actions").performClick()
        rule.mainClock.advanceTimeByFrame()
        val full = disclosureBounds()
        rule.onNodeWithText("Delete").assertIsDisplayed()
        assertTrue(full.top > compact.top)
        rule.onNodeWithText("Fewer actions").performClick()
        rule.mainClock.advanceTimeByFrame()
        assertEquals(compact, disclosureBounds())
        rule.onNodeWithText("Delete").assertDoesNotExist()
    }

    private fun disclosureBounds() =
        rule
            .onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG)
            .fetchSemanticsNode()
            .boundsInRoot

    /** Match a shared first-level slot followed by an unpaired final row, without the outer popup motion. */
    private fun renderGrid(animated: Boolean) {
        val first = listOf("Reply", "Copy", "Save")
        val more = listOf("Keep", "Select", "Share", "Read", "Translate", "Forward", "Info", "Report", "Delete")
        val actions = first.map { action(it, firstLevel = true) } + more.map { action(it, firstLevel = false) }
        val open = mutableStateOf(false)
        rule.setThemed {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides animated) {
                FocusedActionMenu(actions, showingAll = open.value, onShowingAllChange = { open.value = it })
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun fewerActionsCollapsesTheFullSet() {
        render(first = listOf("Reply"), more = listOf("Select", "Info"))
        rule.onNodeWithText("More actions").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Fewer actions").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Select").assertDoesNotExist()
        rule.onNodeWithText("More actions").assertExists()
        assertEquals(0, dismissals)
    }

    /** A cell still fading out after Fewer actions takes no taps and is gone from accessibility at once. */
    @Test
    fun aFadingHiddenActionCannotBeActivated() {
        render(first = listOf("Reply"), more = listOf("Select", "Delete"))
        rule.onNodeWithText("More actions").performClick()
        rule.waitForIdle()
        val deleteCenter =
            rule
                .onNodeWithText("Delete")
                .fetchSemanticsNode()
                .boundsInRoot.center
        val replyTopLeft =
            rule
                .onNodeWithText("Reply")
                .fetchSemanticsNode()
                .boundsInRoot.topLeft
        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Fewer actions").performClick()
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText("Delete").assertDoesNotExist()
        // Touch through a first-level node of the same popup, at where Delete still fades.
        rule.onNodeWithText("Reply").performTouchInput { click(deleteCenter - replyTopLeft) }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals("a fading action does nothing", emptyList<String>(), clicks)
        assertEquals(0, dismissals)
    }

    /** Without actions the grid takes no room rather than a negative height. */
    @Test
    fun anEmptyMenuLaysOut() {
        render(first = emptyList(), more = emptyList())
        rule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG).assertDoesNotExist()
        rule.onNodeWithText("The lifted message", useUnmergedTree = true).assertExists()
    }

    @Test
    fun aSingleHiddenActionStaysOnTheFirstLevel() {
        render(first = listOf("Reply", "Copy"), more = listOf("Delete"))
        rule.onNodeWithText("Delete").assertExists()
        rule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG).assertDoesNotExist()
    }

    @Test
    fun withoutAFirstLevelEveryActionShows() {
        render(first = emptyList(), more = listOf("Select", "Info", "Delete"))
        listOf("Select", "Info", "Delete").forEach { rule.onNodeWithText(it).assertExists() }
        rule.onNodeWithTag(FOCUSED_ACTION_DISCLOSURE_TEST_TAG).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h480dp-mdpi")
    fun theDisclosureStaysReachableAtLargeTextInAShortWindow() {
        render(
            first = listOf("Reply", "Edit", "Copy", "Forward", "Save"),
            more =
                listOf("Keep on screen", "Select text", "Share", "Translate", "Read aloud", "Select", "Info", "Delete"),
            fontScale = 2f,
        )
        rule
            .onNodeWithText("More actions")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Delete").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Fewer actions").performScrollTo().assertIsDisplayed()
    }

    private fun pressBack() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun render(
        first: List<String>,
        more: List<String>,
        fontScale: Float = 1f,
    ) {
        val actions = first.map { action(it, firstLevel = true) } + more.map { action(it, firstLevel = false) }
        rule.setThemed(fontScale = fontScale) {
            FocusedMessageActions(
                sourceBounds = IntRect(0, 260, 360, 340),
                touchY = 300f,
                mine = true,
                actions = actions,
                quickReactions = emptyList(),
                canReact = false,
                selectedReactions = emptySet(),
                previewDescription = "Lifted message",
                previewReady = true,
                preview = { Box(Modifier.size(200.dp, 60.dp)) { Text("The lifted message") } },
                onReact = {},
                onMoreReactions = {},
                onDismiss = { dismissals++ },
            )
        }
        rule.waitForIdle()
    }

    private fun action(
        label: String,
        firstLevel: Boolean,
    ) = FocusedMessageAction(
        label = label,
        supportingLabel = null,
        enabled = true,
        destructive = label == "Delete",
        icon = {},
        onClick = { clicks += label },
        firstLevel = firstLevel,
    )
}
