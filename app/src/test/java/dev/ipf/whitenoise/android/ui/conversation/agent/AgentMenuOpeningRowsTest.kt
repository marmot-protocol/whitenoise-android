package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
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

    /** Where the agent's name, Stop and the mention row are. */
    private fun places(): List<Rect> =
        listOf(
            composeRule.onNodeWithText(name(claude)),
            menuStop(claude.sender),
            composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG),
        ).map(::onScreen)

    private companion object {
        const val MODEL = "model"
        const val EFFORT = "effort"
    }
}
