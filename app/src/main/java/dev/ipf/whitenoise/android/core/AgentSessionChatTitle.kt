package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody

/**
 * The title of the newest of [sessions] that has one, by when each session started, or null when none has a title.
 * With several agents in a chat, the most recently started session names it.
 */
internal fun newestAgentSessionTitle(sessions: List<AgentItem>): String? =
    sessions
        .mapNotNull { item ->
            val title = (item.body as? AgentItemBody.Session)?.title?.takeIf(String::isNotBlank)
            title?.let { item.timelineAt to it }
        }.maxByOrNull { it.first }
        ?.second
