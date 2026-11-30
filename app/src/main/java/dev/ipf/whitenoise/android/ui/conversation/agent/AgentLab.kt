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

/** The lab behind the model these session [settings] name. */
internal fun agentLabForSettings(settings: List<AgentSessionSetting>): AgentLab? =
    agentLabForModel(settings.firstOrNull { it.id == AGENT_MODEL_SETTING_ID }?.value)

private val providerLabs =
    mapOf(
        "openai" to AgentLab.OpenAi,
        "anthropic" to AgentLab.Anthropic,
        "google" to AgentLab.Google,
    )

/** OpenAI's model families: `gpt-4o`, `gpt-5.1`, `gpt-oss-120b`, `chatgpt-4o-latest`, `codex-mini`, `o3`, `o4-mini`. */
private val openAiName = Regex("gpt-\\d.*|(gpt-oss|chatgpt|codex|o\\d+)([-.:_].*)?")
