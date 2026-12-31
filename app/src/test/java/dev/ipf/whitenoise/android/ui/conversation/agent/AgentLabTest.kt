package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.settings.agentHarnessName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The lab behind an agent's model, read from the model name alone. */
class AgentLabTest {
    /** OpenAI's GPT, gpt-oss, Codex and o-series names map to OpenAI, without regard to case. */
    @Test
    fun openAiModels() {
        listOf("gpt-5.1", "GPT-4o", "gpt-3.5-turbo", "gpt-5-codex", "codex-mini-latest", "codex", "chatgpt-4o-latest")
            .forEach { assertEquals(it, AgentLab.OpenAi, agentLabForModel(it)) }
        listOf("gpt-oss-120b", "gpt-oss:20b", "o3", "o4-mini", "O1").forEach {
            assertEquals(it, AgentLab.OpenAi, agentLabForModel(it))
        }
    }

    /** Other models that only start with `gpt` are not OpenAI's, with or without another vendor's prefix. */
    @Test
    fun gptLookalikesAreNotOpenAi() {
        listOf("EleutherAI/gpt-neox-20b", "gpt-neo-2.7b", "gpt-j-6b", "gpt2", "gptq-llama", "codexx", "gpt-ossify")
            .forEach { assertNull(it, agentLabForModel(it)) }
    }

    /** Claude names map to Anthropic and Gemini names to Google. */
    @Test
    fun claudeAndGeminiModels() {
        listOf("claude-opus-4-1", "Claude-Sonnet-4.5", "claude").forEach {
            assertEquals(it, AgentLab.Anthropic, agentLabForModel(it))
        }
        listOf("gemini-2.5-pro", "Gemini-3-Flash").forEach { assertEquals(it, AgentLab.Google, agentLabForModel(it)) }
    }

    /** A provider prefix decides alone, so a router's name for another lab's model keeps the provider's mark. */
    @Test
    fun providerPrefixes() {
        assertEquals(AgentLab.OpenAi, agentLabForModel("openai/gpt-5"))
        assertEquals(AgentLab.OpenAi, agentLabForModel("OpenAI/o3"))
        assertEquals(AgentLab.Anthropic, agentLabForModel("anthropic/claude-sonnet-4"))
        assertEquals(AgentLab.Google, agentLabForModel("google/gemini-2.5-pro"))
        assertEquals(AgentLab.Google, agentLabForModel("google/gemma-3"))
        assertEquals(AgentLab.Anthropic, agentLabForModel("openrouter/anthropic/claude-opus-4"))
        assertEquals(AgentLab.Anthropic, agentLabForModel("  claude-haiku  "))
        // An unknown router prefix leaves the decision to the model name.
        assertEquals(AgentLab.OpenAi, agentLabForModel("azure/gpt-4o"))
    }

    /** Antigravity defaults to the Gemini mark when no other lab's model is named, matching Codex and Claude Code. */
    @Test
    fun antigravityDefaultsToGeminiMark() {
        val gemini = listOf(AgentSessionSetting("model", "Model", "gemini-2.5-pro", emptyList()))
        assertEquals(AgentLab.Google, agentLabFor("antigravity", gemini))
        val claude = listOf(AgentSessionSetting("model", "Model", "claude-sonnet-4", emptyList()))
        assertEquals(AgentLab.Anthropic, agentLabFor("antigravity", claude))
        assertEquals(AgentLab.Google, agentLabFor(" Antigravity ", emptyList()))
        assertEquals(
            AgentLab.Google,
            agentLabFor("antigravity", listOf(AgentSessionSetting("model", "Model", "Orchestrator (Neon)"))),
        )
        assertEquals(
            AgentLab.Google,
            agentLabFor("antigravity", listOf(AgentSessionSetting("model", "Model", "default"))),
        )
        assertEquals(AgentLab.Google, agentLabFor("codex", gemini))
        assertEquals(AgentLab.OpenAi, agentLabFor("codex", emptyList()))
        assertEquals(AgentLab.Anthropic, agentLabFor("claude-code", emptyList()))
        assertEquals(AgentLab.Anthropic, agentLabFor("claude", emptyList()))
        assertEquals(
            AgentLab.Anthropic,
            agentLabFor("claude-code", listOf(AgentSessionSetting("model", "Model", "default"))),
        )
        assertNull(agentLabFor("opencode", emptyList()))
        assertNull(agentLabFor("", emptyList()))
    }

    /** An Antigravity session is named Antigravity for either id it reports, and an unknown id has no name. */
    @Test
    fun antigravityIdsShareOneName() {
        assertEquals("Antigravity", agentHarnessName("antigravity"))
        assertEquals("Antigravity", agentHarnessName("antigravity-acp-server"))
        assertNull(agentHarnessName("antigravity-other"))
    }

    /** Other names, and names that only look alike, fall back to the contact avatar. */
    @Test
    fun unknownModels() {
        listOf(null, "", " ", "/", "llama-3.1-70b", "mistral-large", "qwen3-coder", "deepseek/deepseek-r1", "omni", "o")
            .forEach { assertNull(it, agentLabForModel(it)) }
    }

    /** Only the `model` setting counts; other settings may name anything. */
    @Test
    fun settingsUseTheModelSetting() {
        val effort = AgentSessionSetting("effort", "Effort", "gpt")
        assertNull(agentLabForSettings(listOf(effort)))
        assertNull(agentLabForSettings(listOf(effort, AgentSessionSetting("model", "Model", null))))
        assertEquals(
            AgentLab.Anthropic,
            agentLabForSettings(listOf(effort, AgentSessionSetting("model", "Model", "claude-sonnet-4-5"))),
        )
    }

    /** A refresh that names no model keeps the earlier model and mark rather than the harness fallback. */
    @Test
    fun refreshWithoutAModelKeepsTheEarlierModelAndMark() {
        val seen = SeenAgentMark("s", AgentLab.Google, "gemini-2.5-pro")
        val effort = listOf(AgentSessionSetting("effort", "Effort", "high"))
        assertEquals(seen, agentMarkFor("s", "antigravity", effort, seen))
        assertEquals(seen, agentMarkFor("s", "codex", emptyList(), seen))
        val unmarked = SeenAgentMark("s", null, "llama-3.3-70b")
        assertEquals(unmarked, agentMarkFor("s", "antigravity", emptyList(), unmarked))
        listOf(null, "", "  ").forEach { value ->
            val valueless = listOf(AgentSessionSetting("model", "Model", value))
            assertEquals("model value $value", seen, agentMarkFor("s", "antigravity", valueless, seen))
        }
    }

    /** Without an earlier mark, or for a session that replaced it or names none, the harness alone gives the mark. */
    @Test
    fun anotherSessionWithoutAModelStartsFromTheHarness() {
        val seen = SeenAgentMark("s", AgentLab.Google, "gemini-2.5-pro")
        assertEquals(SeenAgentMark("s", AgentLab.OpenAi, null), agentMarkFor("s", "codex", emptyList()))
        assertEquals(SeenAgentMark("new", AgentLab.OpenAi, null), agentMarkFor("new", "codex", emptyList(), seen))
        assertEquals(SeenAgentMark(null, AgentLab.OpenAi, null), agentMarkFor(null, "codex", emptyList(), seen))
    }

    /** A refresh that names a model decides the text and the mark, an unrecognised model or a model change included. */
    @Test
    fun refreshNamingAModelDecidesTheModelAndMark() {
        val seen = SeenAgentMark("s", AgentLab.Google, "gemini-2.5-pro")
        listOf(
            Triple("opencode", "llama-3.3-70b", null),
            Triple("antigravity", "claude-sonnet-4", AgentLab.Anthropic),
            Triple("antigravity", "default", AgentLab.Google),
        ).forEach { (harness, model, lab) ->
            val named = listOf(AgentSessionSetting("model", "Model", model))
            val label = if (model == "claude-sonnet-4") "Sonnet 4" else model
            assertEquals(SeenAgentMark("s", lab, model, label), agentMarkFor("s", harness, named, seen))
        }
    }
}
