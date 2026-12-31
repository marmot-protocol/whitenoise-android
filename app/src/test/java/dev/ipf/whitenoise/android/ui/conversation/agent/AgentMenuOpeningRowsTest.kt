package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The open menu of one agent while its session starts or changes: no button above its settings moves. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentMenuOpeningRowsTest : AgentStopRoutesCase() {
    /** The first session's settings wait for the next opening. */
    @Test
    fun theFirstSessionMovesNothing() {
        native.records = listOf(claudeTurn)
        openOnly()
        val before = places()
        row(MODEL).assertDoesNotExist()
        update(listOf(claudeTurn, session("c", MODEL, EFFORT, at = 5)))
        assertEquals(before, places())
        row(MODEL).assertDoesNotExist()

        toggleMenu()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        toggleMenu()
        row(MODEL).assertExists()
        row(EFFORT).assertExists()
    }

    /** Before an agent's first session is there, its open turn already says on the button that it is working. */
    @Test
    fun theButtonSaysWorkingBeforeTheFirstSession() {
        native.records = listOf(claudeTurn)
        openOnly()
        menuStop(claude.sender).assertExists()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionContains(", working.", substring = true)
        update(listOf(claudeTurn.finished(), session("c", MODEL)))
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assert(!hasContentDescription(", working.", substring = true))
    }

    /** An agent idle in its shown session still works on a turn of another one, which its Stop means. */
    @Test
    fun theButtonSaysWorkingWhileAnotherSessionsTurnRuns() {
        val elsewhere = claude.turn("o1", "old", 3)
        native.records = listOf(claude.session("old", 0), elsewhere, session("c", MODEL, at = 5))
        openOnly()
        menuStop(claude.sender).assertExists()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionContains(", working.", substring = true)
        val ended = claude.turn("o1", "old", 3, version = 2).finished()
        update(native.records.map { if (it == elsewhere) ended else it })
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assert(!hasContentDescription(", working.", substring = true))
    }

    /** A setting the agent no longer offers keeps its row without a use, and another session's extra one waits. */
    @Test
    fun aSessionWithOtherSettingsMovesNothing() {
        native.records = listOf(session("c", MODEL, EFFORT), claudeTurn)
        openOnly()
        val before = places()
        update(listOf(session("c", MODEL, version = 2), claudeTurn))
        assertEquals("a setting went", before, places())
        row(EFFORT).assertIsNotEnabled()
        update(native.records + claude.session("d", 5))
        assertEquals("a session without settings", before, places())
        update(native.records + session("e", EFFORT, MODEL, at = 6))
        assertEquals("a session with both", before, places())
    }

    /** A prompt restriction that comes and goes while the menu is open is shown as it is, and moves nothing. */
    @Test
    fun aNewPromptRestrictionShowsAtOnce() {
        native.records = listOf(claude.session("c", 1), claudeTurn)
        openOnly()
        assertRestrictionFollows(::places, restrictedAtFirst = false)
    }

    /** One that is there at first leaves its room when another session lifts it. */
    @Test
    fun aLiftedPromptRestrictionGoesAtOnce() {
        native.records = listOf(claude.session("c", 1, prompters = emptyList()), claudeTurn)
        openOnly()
        assertRestrictionFollows(::places, restrictedAtFirst = true)
    }

    /** The same for a new restriction on the page of one of several agents. */
    @Test
    fun aNewPromptRestrictionShowsOnAnAgentsPage() {
        openPage()
        assertRestrictionFollows(::pagePlaces, restrictedAtFirst = false)
    }

    /** The same for a lifted one. */
    @Test
    fun aLiftedPromptRestrictionGoesFromAnAgentsPage() {
        val restricted = claude.session("c", 1, prompters = emptyList())
        native.records = listOf(restricted, codex.session("x", 2), claudeTurn, codexTurn)
        openPage()
        assertRestrictionFollows(::pagePlaces, restrictedAtFirst = true)
    }

    /** Stopping the turn after that leaves the restriction where it is, after what Stop says. */
    @Test
    fun stoppingKeepsANewPromptRestriction() {
        native.records = listOf(claude.session("c", 1), claudeTurn)
        openOnly()
        val before = places()
        update(native.records + claude.session("d", 5, prompters = emptyList()))
        assertRestricted(true)
        menuStop(claude.sender).performClick()
        assertStopped(claudeTurn)
        composeRule
            .onNodeWithText("Stopping… · No one here can prompt ${name(claude)}", useUnmergedTree = true)
            .assertExists()
        assertEquals(before, places())
    }

    /** Claude moves to sessions that limit prompting or not, in turn, and the open menu follows each time. */
    private fun assertRestrictionFollows(
        places: () -> List<Rect>,
        restrictedAtFirst: Boolean,
    ) {
        assertRestricted(restrictedAtFirst)
        val before = places()
        listOf("d" to !restrictedAtFirst, "e" to restrictedAtFirst).forEachIndexed { index, (name, restricted) ->
            val session = claude.session(name, 5 + index, prompters = emptyList<String>().takeIf { restricted })
            update(native.records + session)
            assertRestricted(restricted)
            assertEquals("session $name", before, places())
        }
    }

    private fun assertRestricted(restricted: Boolean) {
        val note = composeRule.onAllNodesWithText("No one here can prompt ${name(claude)}", useUnmergedTree = true)
        note.assertCountEquals(if (restricted) 1 else 0)
    }

    /** Opens Claude's page in the menu of a chat with two agents. */
    private fun openPage() {
        openMenu()
        composeRule.onNodeWithTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.${claude.sender}").performClick()
        settle()
        composeRule.waitForIdle()
    }

    /** Where Stop and the details row of an agent's page are. */
    private fun pagePlaces(): List<Rect> {
        val details = composeRule.onNodeWithText("Agent details")
        return listOf(menuStop(claude.sender), details).map(::onScreen)
    }

    /** Opens the menu in a chat whose only agent is Claude. */
    private fun openOnly() {
        open()
        leave(codex)
        await { native.queries.any { it.sender == claude.sender } && working.size == 1 }
        settle()
        toggleMenu()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
    }

    private fun toggleMenu() {
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        settle()
        composeRule.waitForIdle()
    }

    private fun update(rows: List<TimelineMessageRecordFfi>) {
        composeRule.runOnIdle { show(rows) }
        settle()
        val session = rows.last { it.agentItem?.itemType == "session" }.agentItem?.session
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.session
                ?.session == session
        }
        settle()
        composeRule.waitForIdle()
    }

    private fun session(
        name: String,
        vararg settings: String,
        at: Int = 1,
        version: Int = 1,
    ) = claude.session(name, at, version = version, choices = settings.associateWith { listOf("$it-a", "$it-b") })

    private fun row(setting: String) = composeRule.onNode(hasText(setting))

    /** Where Stop and the mention row are, the parts to press. The name above its line may move with the words. */
    private fun places(): List<Rect> =
        listOf(
            menuStop(claude.sender),
            composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG),
        ).map(::onScreen)

    private companion object {
        const val MODEL = "model"
        const val EFFORT = "effort"
    }
}
