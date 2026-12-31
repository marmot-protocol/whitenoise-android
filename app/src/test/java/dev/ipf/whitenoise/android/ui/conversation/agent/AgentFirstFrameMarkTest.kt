package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AgentTimelinePresentation
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The composer's agent mark comes from rows already loaded, so it is there on the first frame and stays steady. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentFirstFrameMarkTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val agent = AgentRecordingFixtures.AGENT_ID
    private val harness = AgentTranscriptHarness()
    private var controller: ConversationController? = null
    private val models = mutableListOf<String?>()

    /** Reads marks through the same bounded presentation that supplies the first frame. */
    private fun windowMarks(
        rows: List<TimelineMessage>,
        deleted: Set<String>,
        agents: Collection<String>,
    ) = windowAgentMarks(AgentTimelinePresentation { rows }.rows, deleted, agents)

    /** Releases the conversation after each test. */
    @After
    fun release() {
        controller?.onCleared()
    }

    /** The newest usable session row gives the mark, Antigravity defaulting to Gemini even before a model is named. */
    @Test
    fun loadedSessionGivesTheMark() {
        val marks = windowMarks(rows("gemini-2.5-pro"), emptySet(), listOf(agent.uppercase()))
        assertEquals(mapOf(agent.uppercase() to SeenAgentMark(SESSION, AgentLab.Google, "gemini-2.5-pro")), marks)
        val antigravityNoModel = windowMarks(rows(null), emptySet(), listOf(agent))
        assertEquals(SeenAgentMark(SESSION, AgentLab.Google, null), antigravityNoModel[agent])
        val claude = windowMarks(rows("claude-haiku-5-5", harness = "claude"), emptySet(), listOf(agent))
        assertEquals(AgentLab.Anthropic, claude[agent]?.lab)
    }

    /**
     * The harness id the ACP driver sends for Antigravity gives the Gemini mark when its session row names no model or
     * one the app does not recognise, and a recognised model still decides the mark.
     */
    @Test
    fun antigravityAcpSessionGivesTheGeminiMark() {
        listOf(
            null to AgentLab.Google,
            "Orchestrator (Neon)" to AgentLab.Google,
            "claude-sonnet-4" to AgentLab.Anthropic,
        ).forEach { (model, lab) ->
            val marks = windowMarks(rows(model, harness = "antigravity-acp-server"), emptySet(), listOf(agent))
            val label = if (model == "claude-sonnet-4") "Sonnet 4" else model
            assertEquals("model $model", SeenAgentMark(SESSION, lab, model, label), marks[agent])
        }
    }

    /** No cap hides the session row: it is found behind any number of the agent's newer rows. */
    @Test
    fun sessionBehindManyNewerRowsIsFound() {
        val newer =
            (1..6).flatMap { n ->
                AgentRecordingFixtures.load("claude_file_edit", firstId = n * 100).filterNot { it.isSessionRow() }
            }
        assertTrue(newer.size > 24)
        val marks = windowMarks(rows("gemini-2.5-pro") + newer, emptySet(), listOf(agent))
        assertEquals(AgentLab.Google, marks[agent]?.lab)
    }

    /** With two sessions loaded, the newer one gives the mark. */
    @Test
    fun newestSessionWins() {
        val older = rows("claude-haiku-5-5", harness = "claude", session = "older")
        val newer = rows("gemini-2.5-pro", firstId = 100)
        val marks = windowMarks(older + newer, emptySet(), listOf(agent))
        assertEquals(SeenAgentMark(SESSION, AgentLab.Google, "gemini-2.5-pro"), marks[agent])
    }

    /** Nothing is guessed: another sender's session, a deleted session row or an empty window gives no mark. */
    @Test
    fun noLoadedSessionGivesNoMark() {
        val loaded = rows("gemini-2.5-pro")
        assertEquals(emptyMap<String, SeenAgentMark>(), windowMarks(loaded, emptySet(), listOf("33".repeat(32))))
        assertEquals(emptyMap<String, SeenAgentMark>(), windowMarks(emptyList(), emptySet(), listOf(agent)))
        val sessionId = loaded.first { it.isSessionRow() }.record.messageIdHex
        assertEquals(emptyMap<String, SeenAgentMark>(), windowMarks(loaded, setOf(sessionId), listOf(agent)))
    }

    /** The selector's first composition shows the loaded Gemini mark and model while the read is still loading. */
    @Test
    fun firstCompositionShowsTheLoadedMark() {
        val labs = compose(rows("gemini-2.5-pro"))
        assertEquals(AgentLab.Google, labs.first())
        assertEquals("gemini-2.5-pro", models.first())
    }

    /** A window scrolled back from the newest row could hold a replaced session, so it gives no mark. */
    @Test
    fun windowAwayFromTheNewestRowGivesNoMark() {
        val labs = compose(rows("gemini-2.5-pro"), reachesNewest = false)
        assertEquals(listOf<AgentLab?>(null), labs.distinct())
        assertEquals(listOf<String?>(null), models.distinct())
    }

    /** The selector keeps the mark and model it showed when the window moves and when the read names no model. */
    @Test
    fun sameSessionKeepsTheShownMark() {
        val slots = mutableStateOf(listOf(AgentSelectorSlot(agent, null, loading = true)))
        val labs = compose(rows("gemini-2.5-pro"), slots = slots)
        composeRule.runOnUiThread { checkNotNull(controller).timeline = emptyList() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { slots.value = listOf(AgentSelectorSlot(agent, overview(rows(null)), false)) }
        composeRule.waitForIdle()
        assertTrue("a read landed on the button", labs.size > 1)
        assertEquals(listOf(AgentLab.Google), labs.distinct())
        assertEquals(listOf<String?>("gemini-2.5-pro"), models.distinct())
    }

    /** A different session that names no model starts from its own data, not the window's mark or model. */
    @Test
    fun differentSessionStartsFromItsOwnData() {
        val slots = mutableStateOf(listOf(AgentSelectorSlot(agent, null, loading = true)))
        val labs = compose(rows("gemini-2.5-pro"), slots = slots)
        val replaced = overview(rows(null, harness = "opencode", session = "replaced"))
        composeRule.runOnUiThread { slots.value = listOf(AgentSelectorSlot(agent, replaced, false)) }
        composeRule.waitForIdle()
        assertEquals(listOf(AgentLab.Google, null), labs.distinct())
        assertEquals(listOf("gemini-2.5-pro", null), models.distinct())
    }

    /** A replaced Antigravity session without a model keeps the Gemini mark instead of flipping away. */
    @Test
    fun replacedAntigravitySessionWithoutModelKeepsGeminiMark() {
        val slots = mutableStateOf(listOf(AgentSelectorSlot(agent, null, loading = true)))
        val labs = compose(rows("gemini-2.5-pro"), slots = slots)
        val replaced = overview(rows(null, harness = ANTIGRAVITY_HARNESS, session = "replaced"))
        composeRule.runOnUiThread { slots.value = listOf(AgentSelectorSlot(agent, replaced, false)) }
        composeRule.waitForIdle()
        assertEquals(listOf(AgentLab.Google), labs.distinct())
    }

    /** The agent list comes from the rows in the composition they load in, so the button does not lag a frame. */
    @Test
    fun agentsArriveInTheCompositionTheirRowsLoad() {
        val appState = harness.appState("Gemini")
        val conversation = harness.controller(appState, group = false).also { controller = it }
        val frames = mutableListOf<Pair<Int, List<String>>>()
        composeRule.setContent {
            WhiteNoiseTheme {
                val rows = conversation.timeline.size
                val agents = rememberConversationAgentActivity(appState, conversation).knownAgents
                SideEffect { frames += rows to agents }
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { conversation.timeline = rows("gemini-2.5-pro") }
        composeRule.waitForIdle()
        val loaded = frames.filter { (rows, _) -> rows > 0 }
        assertTrue("the rows were composed", loaded.isNotEmpty())
        assertEquals(listOf(agent), loaded.first().second)
    }

    /**
     * Composes the selector entries over [timeline] and returns the agent's mark from each applied composition, with
     * the model text beside it in [models].
     */
    private fun compose(
        timeline: List<TimelineMessage>,
        reachesNewest: Boolean = true,
        slots: MutableState<List<AgentSelectorSlot>> =
            mutableStateOf(listOf(AgentSelectorSlot(agent, null, loading = true))),
    ): List<AgentLab?> {
        val appState = harness.appState("Gemini")
        val conversation = harness.controller(appState, group = false).also { controller = it }
        composeRule.runOnUiThread {
            conversation.timeline = timeline
            conversation.hasMoreAfter = !reachesNewest
        }
        val labs = mutableListOf<AgentLab?>()
        composeRule.setContent {
            WhiteNoiseTheme {
                val entry = rememberAgentSelectorEntries(appState, conversation, slots.value).first.single()
                SideEffect {
                    labs += entry.lab
                    models += entry.modelValue
                }
            }
        }
        composeRule.waitForIdle()
        return labs
    }

    /** The recording's rows with its session naming [model] (or no model) on [harness], under [session]. */
    private fun rows(
        model: String?,
        harness: String = ANTIGRAVITY_HARNESS,
        session: String = SESSION,
        firstId: Int = 1,
    ): List<TimelineMessage> =
        AgentRecordingFixtures.load("claude_file_edit", firstId = firstId).map { row ->
            val item = row.projected?.agentItem
            if (!row.isSessionRow() || item == null) return@map row
            val fields = JSONObject(item.fieldsJson)
            val settings = JSONArray()
            model?.let { settings.put(JSONObject().put("id", AGENT_MODEL_SETTING_ID).put("value", it)) }
            fields.getJSONObject("body").put("settings", settings)
            val changed = item.copy(fieldsJson = fields.toString(), harness = harness, session = session)
            row.copy(projected = row.projected?.copy(agentItem = changed))
        }

    /** The selector's read result for the session row in [rows]. */
    private fun overview(rows: List<TimelineMessage>): AgentSelectorAgent {
        val row = rows.first { it.isSessionRow() }
        val item = checkNotNull(AgentItemReader.read(row.record, row.projected))
        return AgentSelectorAgent(AgentOverview(item, item.body as AgentItemBody.Session, AgentStatus.Idle), 0uL)
    }

    private fun TimelineMessage.isSessionRow() = projected?.agentItem?.itemType == "session"

    private companion object {
        const val SESSION = "gemini-session"
    }
}
