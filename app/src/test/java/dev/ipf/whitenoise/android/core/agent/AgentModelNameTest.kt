package dev.ipf.whitenoise.android.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Short model names keep the version, never guess, and never change what goes back to the agent. */
class AgentModelNameTest {
    /** Known id shapes lose the vendor prefix and the release date and keep their version. */
    @Test
    fun knownIdsBecomeShortNamesWithTheirVersion() {
        listOf(
            "claude-opus-4-6" to "Opus 4.6",
            "claude-sonnet-4-5-20250929" to "Sonnet 4.5",
            "claude-sonnet-4-20250514" to "Sonnet 4",
            "claude-haiku-4-5" to "Haiku 4.5",
            "gpt-5" to "GPT-5",
            "gpt-5.1" to "GPT-5.1",
            "gpt-5.1-codex" to "GPT-5.1 Codex",
            "gpt-5.1-codex-mini" to "GPT-5.1 Codex Mini",
            "anthropic/claude-opus-4-6" to "Opus 4.6",
            "openai/gpt-5.1-codex" to "GPT-5.1 Codex",
        ).forEach { (id, name) -> assertEquals(id, name, shortAgentModelName(id)) }
    }

    /** Any other id is left alone, however close it is to a known shape. */
    @Test
    fun otherIdsAreNotNamed() {
        listOf(
            "",
            "opus",
            "o3",
            "gemini-2.5-pro",
            "llama-3.3-70b",
            "claude-3-5-sonnet-20241022",
            "claude-opus-4-6[1m]",
            "claude-opus-4-6-20250929-v2",
            "openrouter/anthropic/claude-opus-4-6",
            "amazon-bedrock/claude-opus-4-6",
            "openai/claude-opus-4-6",
            "Claude-Opus-4-6",
            "gpt-4o",
            "gpt-5.1-2025-11-13",
        ).forEach { assertNull(it, shortAgentModelName(it)) }
    }

    /** The agent's own label wins over the short name, for the model it names only. */
    @Test
    fun theAgentsLabelWins() {
        val labels = mapOf("claude-opus-4-6" to "Opus (long context)")
        assertEquals(
            mapOf("claude-opus-4-6" to "Opus (long context)", "claude-sonnet-4-5" to "Sonnet 4.5"),
            agentModelNames(listOf("claude-opus-4-6", "claude-sonnet-4-5"), labels),
        )
    }

    /** Two ids that would share a name are shown in full, whether a label or the short name makes them equal. */
    @Test
    fun differentIdsNeverLookTheSame() {
        val dated = listOf("claude-sonnet-4-5", "claude-sonnet-4-5-20250929", "claude-opus-4-6")
        assertEquals(
            mapOf(dated[0] to dated[0], dated[1] to dated[1], dated[2] to "Opus 4.6"),
            agentModelNames(dated, emptyMap()),
        )
        val providers = listOf("anthropic/claude-opus-4-6", "claude-opus-4-6")
        assertEquals(providers.associateWith { it }, agentModelNames(providers, emptyMap()))
        val labelled = listOf("a", "b", "claude-opus-4-6")
        assertEquals(
            labelled.associateWith { it },
            agentModelNames(labelled, mapOf("a" to "opus 4.6", "b" to "Opus 4.6")),
        )
    }

    /** An id shown for one clash may read like another model's name, and only that model gives its name up too. */
    @Test
    fun aSecondClashLeavesUnrelatedNamesAlone() {
        val labels = mapOf("shared" to "Fast", "other" to "Fast", "third" to "shared")
        assertEquals(
            mapOf("shared" to "shared", "other" to "other", "third" to "third", "claude-opus-4-6" to "Opus 4.6"),
            agentModelNames(labels.keys.toList() + "claude-opus-4-6", labels),
        )
    }

    /** Ids that look the same once unseen characters are dropped are told apart, and none reads as another one's id. */
    @Test
    fun idsThatReadTheSameAreToldApart() {
        val ids = listOf("local-model", "local-model ", "local-model (2)")
        val names = agentModelNames(ids, emptyMap())
        assertEquals(listOf("local-model", "local-model\\u0020", "local-model (2)"), ids.map(names::get))
        val setting = AgentSessionSetting(AGENT_MODEL_SETTING_ID, "Model", ids[1], ids)
        assertEquals("local-model\\u0020", setting.displayValue)
        ids.forEach { assertNull("the name shows the id", setting.exactModelId(it)) }
        assertEquals("Model · local-model (2)", setting.requestSummary(ids[2]))
        val hidden = listOf("local\u200bmodel", "localmodel", "localmodel ", "local\u200bmodel ")
        val told = agentModelNames(hidden, emptyMap())
        assertEquals("localmodel", told["localmodel"])
        assertEquals("every id has its own name", hidden.size, told.values.toSet().size)
    }

    /** The setting shows the short name, keeps the exact id beside it, and sends the words it always sent. */
    @Test
    fun aModelSettingShowsTheShortNameAndSendsTheExactWords() {
        val setting =
            AgentSessionSetting(
                AGENT_MODEL_SETTING_ID,
                "Model",
                "claude-opus-4-6",
                listOf("claude-opus-4-6", "claude-sonnet-4-5", "custom-model"),
                optionLabels = mapOf("claude-sonnet-4-5" to "Sonnet"),
            )
        assertEquals("Opus 4.6", setting.displayValue)
        assertEquals("claude-opus-4-6", setting.exactModelId("claude-opus-4-6"))
        assertEquals("Model · claude-opus-4-6", setting.requestSummary("claude-opus-4-6"))
        assertEquals("Sonnet", setting.displayOption("claude-sonnet-4-5"))
        assertEquals("Model · Sonnet", setting.requestSummary("claude-sonnet-4-5"))
        assertEquals("custom-model", setting.displayOption("custom-model"))
        assertNull("the id is already shown", setting.exactModelId("custom-model"))
    }

    /** The current model counts as part of the list even when the agent left it out of its options. */
    @Test
    fun aCurrentModelOutsideTheOptionsStaysDistinct() {
        val setting =
            AgentSessionSetting(
                AGENT_MODEL_SETTING_ID,
                "Model",
                "claude-sonnet-4-5-20250929",
                listOf("claude-sonnet-4-5"),
            )
        assertEquals("claude-sonnet-4-5-20250929", setting.displayValue)
        assertEquals("claude-sonnet-4-5", setting.displayOption("claude-sonnet-4-5"))
    }

    /** Other settings keep their values, even one that looks like a model id. */
    @Test
    fun otherSettingsAreNotRenamed() {
        val setting = AgentSessionSetting("fallback", "Fallback", "gpt-5.1", listOf("gpt-5.1"))
        assertEquals("gpt-5.1", setting.displayValue)
        assertNull(setting.exactModelId("gpt-5.1"))
    }
}
