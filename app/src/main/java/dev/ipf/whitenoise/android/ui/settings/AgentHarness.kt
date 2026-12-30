package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R

/**
 * An agent harness the setup prompt works with. [name] is a product name and stays untranslated; [iconRes] is the
 * project's own one-colour mark, or a neutral monogram where no clean official vector exists. [markInset] pads a
 * mark drawn edge to edge in its viewport so it looks as large as the marks that carry their own margin. [reportedId]
 * is the id its agents report when that differs from [id].
 */
internal data class AgentHarness(
    val id: String,
    val name: String,
    @DrawableRes val iconRes: Int,
    val markInset: Dp = 0.dp,
    val reportedId: String = id,
)

// The Claude and OpenAI marks fill their whole viewport; this brings them to the other marks' roughly 24dp of 28dp.
private val FullBleedMarkInset = 2.dp

/** The harnesses the Marmot Agents installation guide supports, in the order the screen lists them. */
internal val agentHarnesses =
    listOf(
        AgentHarness("claude", "Claude Code", R.drawable.ic_agent_lab_claude, FullBleedMarkInset),
        AgentHarness("codex", "Codex", R.drawable.ic_agent_lab_openai, FullBleedMarkInset),
        AgentHarness("cursor", "Cursor", R.drawable.ic_harness_cursor),
        AgentHarness("opencode", "OpenCode", R.drawable.ic_harness_opencode),
        AgentHarness("hermes", "Hermes", R.drawable.ic_harness_hermes),
        AgentHarness("openclaw", "OpenClaw", R.drawable.ic_harness_openclaw),
        AgentHarness("goose", "Goose", R.drawable.ic_harness_goose),
        AgentHarness("pi", "Pi", R.drawable.ic_harness_pi),
        AgentHarness(
            id = "antigravity",
            name = "Antigravity",
            iconRes = R.drawable.ic_agent_lab_gemini,
            reportedId = "antigravity-acp-server",
        ),
    )

/** The harness's display name for an agent-reported [id], or null when the app does not know it. */
internal fun agentHarnessName(id: String): String? {
    val harness =
        agentHarnesses.firstOrNull { known ->
            known.id.equals(id, ignoreCase = true) || known.reportedId.equals(id, ignoreCase = true)
        }
    return harness?.name
}
