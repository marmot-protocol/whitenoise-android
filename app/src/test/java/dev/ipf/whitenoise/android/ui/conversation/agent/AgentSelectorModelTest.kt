package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which agent the composer's button shows, and which of its settings the menu lets the viewer change. */
class AgentSelectorModelTest {
    /** Waiting for you beats working, which beats waiting for someone else, which beats idle. */
    @Test
    fun theMostUrgentAgentComesFirst() {
        val agents =
            listOf(
                agent("a", AgentStatus.Idle, 40u),
                agent("b", AgentStatus.Waiting, 30u),
                agent("c", AgentStatus.Working, 20u),
                agent("d", AgentStatus.WaitingForYou, 10u),
            )
        assertEquals(listOf("d", "c", "b", "a"), agents.byUrgency().map { it.key })
    }

    /** Among agents with the same status, the most recently active comes first. */
    @Test
    fun recentActivityBreaksTies() {
        val agents =
            listOf(
                agent("old", AgentStatus.Working, 10u),
                agent("new", AgentStatus.Working, 30u),
                agent("idle", AgentStatus.Idle, 50u),
                agent("middle", AgentStatus.Working, 20u),
            )
        assertEquals(listOf("new", "middle", "old", "idle"), agents.byUrgency().map { it.key })
    }

    /** Until a read of an agent succeeds it keeps a loading slot, so a failed read never drops the button. */
    @Test
    fun knownAgentsKeepLoadingSlotsUntilARead() {
        val slots = agentSelectorSlots(listOf("a", "b"), read = emptyList(), settled = emptySet())
        assertEquals(listOf("a", "b"), slots.map { it.pubkeyHex })
        assertTrue(slots.all { it.agent == null && it.loading })
    }

    /** Agents with sessions sort first by urgency, then those without; only failed reads stay loading. */
    @Test
    fun readAgentsLeadAndOthersFollow() {
        val read = listOf(agent("b", AgentStatus.Idle, 10u), agent("C", AgentStatus.Working, 5u))
        val slots = agentSelectorSlots(listOf("a", "b", "c", "d"), read, settled = setOf("a", "b", "c"))
        assertEquals(listOf("C", "b", "a", "d"), slots.map { it.pubkeyHex })
        assertEquals(listOf(true, true, false, false), slots.map { it.agent != null })
        assertEquals(listOf(false, false, false, true), slots.map { it.loading })
    }

    /** An agent that left the chat loses its slot before the next read lands. */
    @Test
    fun readAgentsNoLongerInTheChatAreDropped() {
        val read = listOf(agent("a", AgentStatus.Working, 5u), agent("B", AgentStatus.Idle, 10u))
        val slots = agentSelectorSlots(listOf("b"), read, settled = setOf("a", "b"))
        assertEquals(listOf("B"), slots.map { it.pubkeyHex })
    }

    /** An open options page refinds its setting only for the same session and while it can change. */
    @Test
    fun openOptionsResolveOnlyForTheSameSessionAndAChangeableSetting() {
        val model = AgentSessionSetting("model", "Model", "a", listOf("a", "b"))
        val entry =
            AgentSelectorEntry("AB", "Codex", null, AgentStatus.Idle, null, listOf(AgentSelectorSetting(model, true)))
                .copy(session = "s1")
        assertEquals(entry to model, listOf(entry).resolveSetting("ab", "s1", "model"))
        assertEquals(null, listOf(entry).resolveSetting("ab", "s2", "model"))
        assertEquals(null, listOf(entry).resolveSetting("ab", "s1", "effort"))
        val locked = entry.copy(settings = listOf(AgentSelectorSetting(model, false)))
        assertEquals(null, listOf(locked).resolveSetting("ab", "s1", "model"))
        assertEquals(null, emptyList<AgentSelectorEntry>().resolveSetting("ab", "s1", "model"))
    }

    /** The open menu keeps the order it opened with; an agent that joined since comes last. */
    @Test
    fun menuOrderFollowsTheSnapshot() {
        fun entry(key: String) = AgentSelectorEntry(key, key, null, null, null, emptyList())
        val live = listOf(entry("new"), entry("B"), entry("a"))
        assertEquals(listOf("a", "B", "new"), live.inMenuOrder(listOf("a", "b")).map { it.pubkeyHex })
        assertEquals(live, live.inMenuOrder(emptyList()))
    }

    @Test
    fun modelAndEffortCanOpenWithoutPresetsForEachWritableAgent() {
        val settings =
            listOf("model", "effort", "cwd", "sandbox").map { id ->
                AgentSelectorSetting(AgentSessionSetting(id, id, null), enabled = true)
            }
        val first = AgentSelectorEntry("a", "One", null, AgentStatus.Working, null, settings, session = "s")
        val second = first.copy(pubkeyHex = "b", name = "Two", status = AgentStatus.Idle)
        val entries = listOf(first.copy(targeted = true), second)
        assertEquals(listOf(true, true, false, false), settings.map { it.opensOptions })
        assertEquals(listOf("model", "effort"), second.quickSettings.map { it.setting.id })
        assertEquals(second, entries.resolveSetting("b", "s", "model")?.first)
        assertEquals("a", entries.resolveSetting("a", "s", "effort")?.first?.pubkeyHex)
        val pending = first.copy(settings = settings.map { it.copy(enabled = false) })
        assertEquals(null, listOf(pending, second).resolveSetting("a", "s", "model"))
        assertEquals(second, listOf(pending, second).resolveSetting("b", "s", "model")?.first)
    }

    @Test
    fun typedSettingsRespectSessionRightsAndRejectStaleEdits() {
        val model = AgentSessionSetting("model", "Model", null)
        val effort = AgentSessionSetting("effort", "Effort", "low", approve = true)
        val rights = AgentSessionRights(prompt = members(VIEWER), approve = members(OTHER))
        val agent = overview(rights = rights)
        val session = agent.copy(body = agent.body.copy(settings = listOf(model, effort)))
        val settings = agentSelectorSettings(session, VIEWER, false, true)
        assertEquals(listOf(true, false), settings.map { it.opensOptions })
        assertEquals(listOf(false, true), agentSelectorSettings(session, OTHER, false, true).map { it.opensOptions })
        assertTrue(agentSelectorSettings(session, VIEWER, true, true).none { it.opensOptions })
        assertTrue(agentSelectorSettings(session, VIEWER, false, false).none { it.opensOptions })
        val entry = AgentSelectorEntry("a", "One", null, AgentStatus.Idle, null, settings, session = "s")
        val key = AgentSelectorPage.Options("a", "s", "model", editing = model)
        assertTrue(listOf(entry).resolvePage(key) is ResolvedAgentPage.Options)
        val changed = entry.copy(settings = listOf(AgentSelectorSetting(model.copy(value = "new"), true)))
        assertEquals(null, listOf(changed).resolvePage(key))
        assertEquals(null, listOf(entry.copy(pubkeyHex = "b")).resolvePage(key))
        assertEquals(null, emptyList<AgentSelectorEntry>().resolvePage(key))
        assertEquals(null, listOf(entry).resolvePage(key.copy(editing = null)))
    }

    /** With every gate open, each setting the viewer has the right for is enabled. */
    @Test
    fun openGatesEnableSettingsWithRights() {
        val rights = AgentSessionRights(prompt = AgentRightHolders.Everyone, approve = members(OTHER))
        val settings = agentSelectorSettings(overview(rights = rights), VIEWER, readOnly = false, requestIdle = true)

        assertEquals(listOf(true, false, true), settings.map { it.enabled })
        assertEquals(listOf(true, false, false), settings.map { it.opensOptions })
        val open = agentSelectorSettings(overview(), VIEWER, readOnly = false, requestIdle = true)
        assertEquals(listOf(true, true, true), open.map { it.enabled })
    }

    /** A read-only chat, a closed or unnamed session and a request in flight each disable every setting. */
    @Test
    fun closedGatesDisableEverySetting() {
        fun disabled(settings: List<AgentSelectorSetting>) = settings.none { it.enabled || it.opensOptions }

        assertTrue(disabled(agentSelectorSettings(overview(), VIEWER, readOnly = true, requestIdle = true)))
        assertTrue(disabled(agentSelectorSettings(overview(), VIEWER, readOnly = false, requestIdle = false)))
        val closed = overview(state = AgentItemState.Done)
        assertFalse(closed.sessionCanSend)
        assertTrue(disabled(agentSelectorSettings(closed, VIEWER, readOnly = false, requestIdle = true)))
        val unnamed = overview(session = null)
        assertTrue(disabled(agentSelectorSettings(unnamed, VIEWER, readOnly = false, requestIdle = true)))
    }

    /** A viewer the agent does not list may change nothing, and an unknown viewer neither. */
    @Test
    fun rightsGateEachSetting() {
        val nobody = AgentSessionRights(prompt = members(OTHER), approve = members(OTHER))
        assertTrue(agentSelectorSettings(overview(rights = nobody), VIEWER, false, true).none { it.enabled })
        assertTrue(agentSelectorSettings(overview(rights = nobody), OTHER, false, true).all { it.enabled })
        val listed = AgentSessionRights(prompt = members(VIEWER), approve = members(VIEWER))
        assertTrue(agentSelectorSettings(overview(rights = listed), null, false, true).none { it.enabled })
    }

    /** Quick composer controls include only changeable settings, prioritizing model then effort and capping at two. */
    @Test
    fun quickSettingsKeepOnlyActionableControlsPrioritizedAndCapped() {
        val entry =
            AgentSelectorEntry(
                pubkeyHex = AGENT,
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.OpenAi,
                settings =
                    listOf(
                        AgentSelectorSetting(
                            AgentSessionSetting("cwd", "Folder", "/work"),
                            enabled = true,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("sandbox", "Sandbox", "read-only", listOf("read-only")),
                            enabled = false,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("mode", "Mode", "default", listOf("default", "plan")),
                            enabled = true,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("effort", "Reasoning effort", "medium", listOf("low", "medium")),
                            enabled = true,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "o3")),
                            enabled = true,
                        ),
                    ),
            )
        assertEquals(listOf("model", "effort"), entry.quickSettings.map { it.setting.id })
        assertEquals("gpt-5.1", entry.modelValue)
    }

    private val AgentSelectorAgent.key: String get() = overview.agentPubkeyHex

    private fun agent(
        key: String,
        status: AgentStatus,
        activity: ULong,
    ) = AgentSelectorAgent(overview(agent = key).copy(status = status), activity)

    private fun overview(
        agent: String = AGENT,
        rights: AgentSessionRights? = null,
        state: AgentItemState = AgentItemState.Running,
        session: String? = "session-1",
    ): AgentOverview {
        val body =
            AgentItemBody.Session(
                settings =
                    listOf(
                        AgentSessionSetting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "gpt-5.1-codex")),
                        AgentSessionSetting("sandbox", "Sandbox", "read-only", listOf("read-only"), approve = true),
                        AgentSessionSetting("cwd", "Folder", "/work"),
                    ),
                rights = rights,
            )
        val item =
            AgentItem(
                rowId = "row-$agent",
                agentPubkeyHex = agent,
                version = 1,
                state = state,
                title = "",
                text = "",
                itemId = "item-$agent",
                session = session,
                turn = null,
                body = body,
            )
        return AgentOverview(item, body, AgentStatus.Idle)
    }

    private fun members(vararg keys: String) = AgentRightHolders.Members(keys.toList())

    private companion object {
        val AGENT = "aa".repeat(32)
        val VIEWER = "bb".repeat(32)
        val OTHER = "cc".repeat(32)
    }
}
