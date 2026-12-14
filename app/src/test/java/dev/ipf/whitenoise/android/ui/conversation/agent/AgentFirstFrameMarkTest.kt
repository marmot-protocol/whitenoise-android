package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The composer's agent mark comes from rows already loaded, so it is there on the first frame and stays steady. */
class AgentFirstFrameMarkTest {
    private val agent = AgentRecordingFixtures.AGENT_ID

    /** The recording's rows with the session row naming [model] on [harness]. */
    private fun rows(
        model: String,
        harness: String = "gemini",
    ): List<TimelineMessage> =
        AgentRecordingFixtures.load("claude_file_edit").map { row ->
            val item = row.projected?.agentItem
            if (item == null || item.itemType != "session") return@map row
            val fields = JSONObject(item.fieldsJson)
            fields.getJSONObject("body").getJSONArray("settings").getJSONObject(0).put("value", model)
            val changed = item.copy(fieldsJson = fields.toString(), harness = harness)
            row.copy(projected = row.projected?.copy(agentItem = changed))
        }

    /** A loaded Gemini session gives the Gemini mark with no read, even on the Antigravity harness. */
    @Test
    fun loadedGeminiSessionGivesTheMarkSynchronously() {
        assertEquals(AgentLab.Google, timelineAgentLab(rows("gemini-2.5-pro"), emptySet(), agent))
        assertEquals(AgentLab.Google, timelineAgentLab(rows("gemini-2.5-pro", "antigravity"), emptySet(), agent))
        assertEquals(AgentLab.Google, timelineAgentLab(rows("gemini-2.5-pro"), emptySet(), agent.uppercase()))
    }

    /** Other labs keep their own mark, and an unrecognised model keeps the avatar. */
    @Test
    fun otherModelsKeepTheirMark() {
        assertEquals(AgentLab.Anthropic, timelineAgentLab(rows("claude-haiku-5-5", "claude"), emptySet(), agent))
        assertNull(timelineAgentLab(rows("mystery-model", "custom"), emptySet(), agent))
    }

    /** Nothing is guessed: another sender's session, a deleted row or an empty window gives no mark. */
    @Test
    fun noLoadedSessionGivesNoMark() {
        val loaded = rows("gemini-2.5-pro")
        assertNull(timelineAgentLab(loaded, emptySet(), "33".repeat(32)))
        assertNull(timelineAgentLab(emptyList(), emptySet(), agent))
        val session = loaded.first { it.projected?.agentItem?.itemType == "session" }
        assertNull(timelineAgentLab(loaded, setOf(session.projected!!.messageIdHex), agent))
    }

    /** The first-frame mark and a later refresh that names no model agree, so the button does not swap marks. */
    @Test
    fun refreshWithoutModelKeepsTheFirstFrameMark() {
        val first = timelineAgentLab(rows("gemini-2.5-pro", "antigravity"), emptySet(), agent)
        val refreshed =
            agentLabAfterRefresh("antigravity", emptyList<AgentSessionSetting>(), first, hadPrevious = true)
        assertEquals(AgentLab.Google, refreshed)
    }
}
