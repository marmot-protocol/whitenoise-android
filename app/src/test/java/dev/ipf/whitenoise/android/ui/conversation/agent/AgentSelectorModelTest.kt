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

    /** The open menu keeps the agents and the order it opened with; an agent that joined since waits. */
    @Test
    fun menuOrderFollowsTheSnapshot() {
        fun entry(key: String) = AgentSelectorEntry(key, key, null, null, null, emptyList())
        val live = listOf(entry("new"), entry("B"), entry("a"))
        assertEquals(listOf("a", "B"), live.inMenuOrder(listOf("a", "b", "gone")).map { it.pubkeyHex })
    }

    /** With every gate open, each setting the viewer has the right for is enabled; paths stay in details. */
    @Test
    fun openGatesEnableSettingsWithRights() {
        val rights = AgentSessionRights(prompt = AgentRightHolders.Everyone, approve = members(OTHER))
        val settings = agentSelectorSettings(overview(rights = rights), VIEWER, readOnly = false, requestIdle = true)

        assertEquals(listOf(true, false, true), settings.map { it.enabled })
        assertEquals(listOf(true, false, false), settings.map { it.opensOptions })
        val open = agentSelectorSettings(overview(), VIEWER, readOnly = false, requestIdle = true)
        assertEquals(listOf(true, true, true), open.map { it.enabled })
    }

    /** A read-only chat or a request in flight disables settings; joined and ended current sessions keep them open. */
    @Test
    fun closedGatesDisableEverySetting() {
        fun disabled(settings: List<AgentSelectorSetting>) = settings.none { it.enabled || it.opensOptions }

        assertTrue(disabled(agentSelectorSettings(overview(), VIEWER, readOnly = true, requestIdle = true)))
        val pending = agentSelectorSettings(overview(), VIEWER, readOnly = false, requestIdle = false)
        assertTrue(disabled(pending))
        // A request in flight keeps the rows; a chat that is read-only has none.
        assertEquals(listOf(true, true, false), pending.map { it.waits })
        val closedSettings = agentSelectorSettings(overview(), VIEWER, readOnly = true, requestIdle = false)
        assertTrue(closedSettings.none { it.waits })
        val closed = overview(state = AgentItemState.Done)
        assertFalse(closed.sessionCanSend)
        assertEquals(
            listOf(true, true, true),
            agentSelectorSettings(closed, VIEWER, readOnly = false, requestIdle = true).map { it.enabled },
        )
        val joined = overview(state = AgentItemState.Done, session = null)
        assertFalse(joined.sessionCanSend)
        val rights = AgentSessionRights(prompt = members(VIEWER), approve = members(OTHER))
        assertEquals(
            listOf(true, false, true),
            agentSelectorSettings(
                overview(rights = rights, state = AgentItemState.Done, session = null),
                VIEWER,
                readOnly = false,
                requestIdle = true,
            ).map { it.enabled },
        )
        val joinedEntry =
            AgentSelectorEntry(
                AGENT,
                "Codex",
                null,
                AgentStatus.Idle,
                null,
                agentSelectorSettings(joined, VIEWER, readOnly = false, requestIdle = true),
                session = null,
            )
        assertEquals(
            joinedEntry to joined.body.settings.first(),
            listOf(joinedEntry).resolveSetting(AGENT, null, "model"),
        )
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

    /** Quick composer controls are a changeable Model and Reasoning effort in the session's order, without Mode. */
    @Test
    fun quickSettingsKeepOnlyChangeableModelAndEffortInOrder() {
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
                            AgentSessionSetting("effort", "Reasoning effort", "medium", listOf("low", "medium")),
                            enabled = true,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "o3")),
                            enabled = true,
                        ),
                        AgentSelectorSetting(
                            AgentSessionSetting("mode", "Mode", "default", listOf("default", "plan")),
                            enabled = true,
                        ),
                    ),
            )
        assertEquals(listOf("effort", "model"), entry.quickSettings.map { it.setting.id })
        assertEquals("GPT-5.1", entry.modelValue)
    }

    /** A read-only Model leaves the quick rows and is still the entry's model value, which the menu summary shows. */
    @Test
    fun readOnlyModelLeavesTheQuickRowsButKeepsItsValue() {
        val entry =
            AgentSelectorEntry(
                pubkeyHex = AGENT,
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.OpenAi,
                settings =
                    listOf(
                        AgentSelectorSetting(AgentSessionSetting("model", "Model", "gpt-5.1"), enabled = false),
                        AgentSelectorSetting(
                            AgentSessionSetting("effort", "Reasoning effort", "medium", listOf("low", "medium")),
                            enabled = true,
                        ),
                    ),
            )
        assertEquals(listOf("effort"), entry.quickSettings.map { it.setting.id })
        assertEquals("GPT-5.1", entry.modelValue)
    }

    /**
     * A refresh omitting the model setting keeps the published display label while preserving wire-value lab
     * detection.
     */
    @Test
    fun agentMarkForRetainsPublishedModelLabelAcrossRefresh() {
        val modelSetting =
            AgentSessionSetting(
                id = "model",
                label = "Model",
                value = "gpt-6.2-sol",
                options = listOf("gpt-6.2-sol"),
                optionLabels = mapOf("gpt-6.2-sol" to "Sol 6.2"),
            )
        val first = agentMarkFor("sess-1", "codex", listOf(modelSetting))
        assertEquals(AgentLab.OpenAi, first.lab)
        assertEquals("gpt-6.2-sol", first.model)
        assertEquals("Sol 6.2", first.modelLabel)

        val refreshed = agentMarkFor("sess-1", "codex", emptyList(), seen = first)
        assertEquals(AgentLab.OpenAi, refreshed.lab)
        assertEquals("gpt-6.2-sol", refreshed.model)
        assertEquals("Sol 6.2", refreshed.modelLabel)

        val entry =
            AgentSelectorEntry(
                pubkeyHex = AGENT,
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = refreshed.lab,
                settings = emptyList(),
                knownModel = refreshed.modelLabel,
            )
        assertEquals("Sol 6.2", entry.modelValue)
    }

    /** A named owner limits an owner-only control to that owner; without one, the declared right alone decides. */
    @Test
    fun ownerOnlyControlsNeedBothOwnershipAndTheDeclaredRight() {
        val setting = AgentSessionSetting("activity", "Activity", "full", approve = true, requiredOwner = VIEWER)
        val restricted = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Members(listOf(OTHER)))
        val everyone = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone)
        assertTrue(everyone.allowsChange(setting, VIEWER))
        assertFalse(everyone.allowsChange(setting, OTHER))
        assertFalse(restricted.allowsChange(setting, VIEWER))
        val unnamed = setting.copy(requiredOwner = null)
        assertTrue(restricted.allowsChange(unnamed, OTHER))
        assertFalse(restricted.allowsChange(unnamed, VIEWER))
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
