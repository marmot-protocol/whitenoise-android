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
 * provider prefix such as `openai/` or `anthropic/` decides alone; otherwise the model name does: `gpt`, `chatgpt`,
 * `codex` and the `o` series are OpenAI, `claude` is Anthropic and `gemini` is Google.
 */
internal fun agentLabForModel(model: String?): AgentLab? {
    val lowered = model.orEmpty().lowercase()
    val parts = lowered.split('/').map { it.trim() }.filter { it.isNotEmpty() }
    val name = parts.lastOrNull().orEmpty()
    val provider = parts.dropLast(1).firstNotNullOfOrNull { providerLabs[it] }
    return provider ?: when {
        name.startsWith("claude") -> AgentLab.Anthropic
        name.startsWith("gemini") -> AgentLab.Google
        openAiNames.any { name.startsWith(it) } || openAiReasoningName.matches(name) -> AgentLab.OpenAi
        else -> null
    }
}

/** The lab behind the model these session [settings] name. */
internal fun agentLabForSettings(settings: List<AgentSessionSetting>): AgentLab? =
    agentLabForModel(settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.value)

private val providerLabs =
    mapOf(
        "openai" to AgentLab.OpenAi,
        "anthropic" to AgentLab.Anthropic,
        "google" to AgentLab.Google,
    )

private val openAiNames = listOf("gpt", "chatgpt", "codex")

/** OpenAI's reasoning models: `o1`, `o3-mini`, `o4-mini` and later. */
private val openAiReasoningName = Regex("o\\d+([-.:_].*)?")
