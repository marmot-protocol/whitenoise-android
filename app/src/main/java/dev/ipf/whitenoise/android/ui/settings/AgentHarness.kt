package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import dev.ipf.whitenoise.android.R

/**
 * An agent harness the setup prompt works with. [name] is a product name and stays untranslated; [iconRes] is the
 * project's own one-colour mark, or a neutral monogram where no clean official vector exists.
 */
internal data class AgentHarness(
    val id: String,
    val name: String,
    @DrawableRes val iconRes: Int,
)

/** The harnesses the Marmot Agents installation guide supports, in the order the screen lists them. */
internal val agentHarnesses =
    listOf(
        AgentHarness("claude", "Claude Code", R.drawable.ic_agent_lab_claude),
        AgentHarness("codex", "Codex", R.drawable.ic_agent_lab_openai),
        AgentHarness("cursor", "Cursor", R.drawable.ic_harness_cursor),
        AgentHarness("opencode", "OpenCode", R.drawable.ic_harness_opencode),
        AgentHarness("hermes", "Hermes", R.drawable.ic_harness_hermes),
        AgentHarness("openclaw", "OpenClaw", R.drawable.ic_harness_openclaw),
        AgentHarness("goose", "Goose", R.drawable.ic_harness_goose),
        AgentHarness("pi", "Pi", R.drawable.ic_harness_pi),
        AgentHarness("antigravity", "Antigravity", R.drawable.ic_harness_antigravity),
    )

/** The harness's display name for an agent-reported [id], or null when the app does not know it. */
internal fun agentHarnessName(id: String): String? {
    val harness = agentHarnesses.firstOrNull { it.id.equals(id, ignoreCase = true) }
    return harness?.name
}
