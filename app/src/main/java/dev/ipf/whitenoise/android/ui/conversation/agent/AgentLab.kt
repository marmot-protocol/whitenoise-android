package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting

/** The lab behind an agent's model, whose mark the composer's agent button shows. */
internal enum class AgentLab {
    OpenAi,
    Anthropic,
    Google,
}

/** The session setting that names the agent's model. */
internal const val AGENT_MODEL_SETTING_ID = "model"

/**
 * The lab that makes [model], or null when the name is not one this app recognises. Names compare without case. A
 * provider prefix such as `openai/` or `anthropic/` decides alone; otherwise the model name does. OpenAI's names are
 * its families only, `gpt-` with a version number, `gpt-oss`, `chatgpt`, `codex` and the `o` series, so other models
 * that merely start with `gpt`, such as `gpt-neox`, keep the agent's avatar. `claude` is Anthropic and `gemini` Google.
 */
internal fun agentLabForModel(model: String?): AgentLab? {
    val lowered = model.orEmpty().lowercase()
    val parts = lowered.split('/').map { it.trim() }.filter { it.isNotEmpty() }
    val name = parts.lastOrNull().orEmpty()
    val provider = parts.dropLast(1).firstNotNullOfOrNull { providerLabs[it] }
    return provider ?: when {
        name.startsWith("claude") -> AgentLab.Anthropic
        name.startsWith("gemini") -> AgentLab.Google
        openAiName.matches(name) -> AgentLab.OpenAi
        else -> null
    }
}

/** The harness id an Antigravity agent reports. */
internal const val ANTIGRAVITY_HARNESS = "antigravity"

/** The harness id Antigravity's own ACP server gives, which its connector sends on unchanged. */
internal const val ANTIGRAVITY_ACP_HARNESS = "antigravity-acp-server"

/**
 * The mark for an agent running [harness] with these session [settings]. A recognised model decides the mark on any
 * harness; before a session names one (or when the model name is not recognised), default-lab harnesses
 * (`claude-code`, `claude`, `codex`, and `antigravity` by either of its ids) fall back to their own lab mark.
 */
internal fun agentLabFor(
    harness: String,
    settings: List<AgentSessionSetting>,
): AgentLab? = agentLabForSettings(settings) ?: harnessDefaultLabs[harness.trim().lowercase()]

/**
 * The model and mark to show for an agent whose session is [session], given what it showed before ([seen]). A session
 * that names a model decides both, an unrecognised model included, so a real model change always shows. A refresh of
 * the same session that names no model (no `model` row, or one with no value) keeps both, so the text and the mark
 * agree and never swap while session data arrives. Any other session starts from its own data.
 */
internal fun agentMarkFor(
    session: String?,
    harness: String,
    settings: List<AgentSessionSetting>,
    seen: SeenAgentMark? = null,
): SeenAgentMark {
    val setting = settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }
    val model = setting?.value?.takeIf { it.isNotBlank() }
    val modelLabel = setting?.displayValue?.takeIf { it.isNotBlank() } ?: model
    val kept = seen?.takeIf { model == null && session != null && it.session == session }
    return kept ?: SeenAgentMark(session, agentLabFor(harness, settings), model, modelLabel)
}

/** The lab behind the model these session [settings] name. */
internal fun agentLabForSettings(settings: List<AgentSessionSetting>): AgentLab? =
    agentLabForModel(settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.value)

private val harnessDefaultLabs =
    mapOf(
        "claude-code" to AgentLab.Anthropic,
        "claude" to AgentLab.Anthropic,
        "codex" to AgentLab.OpenAi,
        ANTIGRAVITY_HARNESS to AgentLab.Google,
        ANTIGRAVITY_ACP_HARNESS to AgentLab.Google,
    )

private val providerLabs =
    mapOf(
        "openai" to AgentLab.OpenAi,
        "anthropic" to AgentLab.Anthropic,
        "google" to AgentLab.Google,
    )

/** OpenAI's model families: `gpt-4o`, `gpt-5.1`, `gpt-oss-120b`, `chatgpt-4o-latest`, `codex-mini`, `o3`, `o4-mini`. */
private val openAiName = Regex("gpt-\\d.*|(gpt-oss|chatgpt|codex|o\\d+)([-.:_].*)?")
