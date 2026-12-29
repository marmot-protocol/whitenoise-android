package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting

/**
 * One agent as the composer's agent button and its menu show it. [status], [lab] and [session] stay null until a read
 * finds the agent's session; [loading] says that read is still to come.
 */
@Immutable
internal data class AgentSelectorEntry(
    val pubkeyHex: String,
    val name: String,
    val pictureUrl: String?,
    val status: AgentStatus?,
    val lab: AgentLab?,
    val settings: List<AgentSelectorSetting>,
    val loading: Boolean = false,
    val session: String? = null,
    /** The owner's name for this install of the agent, when its session gives one. */
    val label: String? = null,
    /**
     * Names of the members who may prompt, when the agent lists members and the viewer is not among them.
     * Empty when the agent lists nobody; null when anyone or the viewer may prompt.
     */
    val promptHolders: List<String>? = null,
    /** True while the viewer's messages go to this agent, mentioning it first. */
    val targeted: Boolean = false,
    /** Whether remote profile-image fetches are allowed for this agent in the current conversation. */
    val allowRemoteAvatarFetch: Boolean = true,
    /** The decoded picture MarmotKit stores for this agent; while present the public [pictureUrl] is not fetched. */
    val picture: ImageBitmap? = null,
    /** The model the session named before, for when [settings] name none: not read yet, or left out of a refresh. */
    val knownModel: String? = null,
    /** The exact id behind [knownModel] when that is shown by a shorter name. */
    val knownModelId: String? = null,
    /** Stop for the turn this agent is working on; null while it has none or the viewer cannot send controls. */
    val stop: AgentItemActions? = null,
) {
    private val reportedModel: AgentSessionSetting?
        get() =
            settings
                .firstOrNull { it.setting.id == AGENT_MODEL_SETTING_ID }
                ?.setting
                ?.takeUnless { it.displayValue.isNullOrBlank() }

    /** The display label for the model the agent's session reported, if any. */
    val modelValue: String? get() = reportedModel?.displayValue ?: knownModel

    /** The exact id behind [modelValue] for TalkBack, or null when [modelValue] already shows it. */
    val modelId: String?
        get() {
            val shown = reportedModel ?: return knownModelId
            return shown.value?.let(shown::exactModelId)
        }

    /**
     * The composer popup's quick settings: Model and Reasoning effort when the viewer may change them, in the session's
     * order. One that only [waits][AgentSelectorSetting.waits] keeps its row, so no button moves when a request ends.
     * Every other setting, and a read-only Model or effort, stays in Agent details.
     */
    val quickSettings: List<AgentSelectorSetting>
        get() = settings.filter { (it.opensOptions || it.waits) && it.setting.id in AGENT_QUICK_SETTING_IDS }

    /**
     * The quick settings of [opening], the same agent's entry when its page of the menu opened, as they are now. A row
     * that joins or goes would move the header, Stop and the mention row above it, so a new setting waits for the next
     * opening. One that can no longer be changed keeps its row, disabled, and one that is gone shows no value.
     */
    fun quickSettingsSince(opening: AgentSelectorEntry): List<AgentSelectorSetting> =
        opening.quickSettings.map { row ->
            val now = settings.firstOrNull { it.setting.id == row.setting.id }
            now?.copy(enabled = now.opensOptions) ?: row.copy(setting = row.setting.copy(value = null), enabled = false)
        }
}

/** The settings the composer's agent menu offers directly: the model and its reasoning effort. */
private val AGENT_QUICK_SETTING_IDS = setOf(AGENT_MODEL_SETTING_ID, "effort")

/**
 * A session setting in the menu; [enabled] says whether the viewer may change it now, and [waits] that the viewer may
 * once the agent has settled the request in flight.
 */
@Immutable
internal data class AgentSelectorSetting(
    val setting: AgentSessionSetting,
    val enabled: Boolean,
    val waits: Boolean = false,
) {
    /** Keep choice controls reachable while the agent is still publishing its list. */
    val opensOptions: Boolean get() = enabled && !setting.needsPath
}

/** An agent's overview with the time of its newest session or turn, which breaks ties between equally urgent agents. */
@Immutable
internal data class AgentSelectorAgent(
    val overview: AgentOverview,
    val lastActivityAt: ULong,
)

/** The mark, wire model, and display label an agent last showed, and the session it showed them for. */
internal data class SeenAgentMark(
    val session: String?,
    val lab: AgentLab?,
    val model: String?,
    val modelLabel: String? = model,
) {
    /** The exact [model] id when [modelLabel] shows another name for it. */
    val modelId: String? get() = model?.takeIf { it != modelLabel }
}

/** A known agent of the chat, with its read overview once a read has found its session. */
@Immutable
internal data class AgentSelectorSlot(
    val pubkeyHex: String,
    val agent: AgentSelectorAgent?,
    val loading: Boolean,
)

/**
 * The composer's agent slots in button order: the [read] agents with sessions by urgency, then the rest of [agents].
 * A read agent no longer in [agents] is dropped at once instead of waiting for the next read.
 * An agent stays loading until a read of it succeeds; [settled] holds the lowercase keys of agents read so far.
 */
internal fun agentSelectorSlots(
    agents: List<String>,
    read: List<AgentSelectorAgent>,
    settled: Set<String>,
): List<AgentSelectorSlot> {
    val current = agents.mapTo(HashSet()) { it.lowercase() }
    val found =
        read
            .filter { it.overview.agentPubkeyHex.lowercase() in current }
            .byUrgency()
            .map { AgentSelectorSlot(it.overview.agentPubkeyHex, it, loading = false) }
    val seen = found.mapTo(HashSet()) { it.pubkeyHex.lowercase() }
    val rest =
        agents
            .filterNot { it.lowercase() in seen }
            .map { AgentSelectorSlot(it, null, loading = it.lowercase() !in settled) }
    return found + rest
}

/**
 * The agent and setting an open options page belongs to, found again in the current [entries]: null once the agent's
 * session has changed or the setting is gone or may no longer be changed.
 */
internal fun List<AgentSelectorEntry>.resolveSetting(
    agent: String,
    session: String?,
    setting: String,
): Pair<AgentSelectorEntry, AgentSessionSetting>? =
    firstOrNull { it.pubkeyHex.equals(agent, ignoreCase = true) && it.session == session }?.let { entry ->
        entry.settings.firstOrNull { it.setting.id == setting && it.opensOptions }?.let { entry to it.setting }
    }

/**
 * The entries in the menu's [order] of agent keys, taken when it opened. An agent that joined since waits for the next
 * opening, because a new row would move the others.
 */
internal fun List<AgentSelectorEntry>.inMenuOrder(order: List<String>): List<AgentSelectorEntry> {
    val live = associateBy { it.pubkeyHex.lowercase() }
    return order.mapNotNull { live[it.lowercase()] }
}

/**
 * Orders agents for the composer: an agent waiting for the viewer first, then working, then waiting for someone else,
 * then idle, and within each status the most recently active first. The button shows the first.
 */
internal fun List<AgentSelectorAgent>.byUrgency(): List<AgentSelectorAgent> =
    sortedWith(compareBy<AgentSelectorAgent> { it.overview.status.urgency }.thenByDescending { it.lastActivityAt })

private val AgentStatus.urgency: Int
    get() =
        when (this) {
            AgentStatus.WaitingForYou -> 0
            AgentStatus.Working -> 1
            AgentStatus.Waiting -> 2
            AgentStatus.Idle -> 3
        }

/**
 * The overview's settings, gated as the agent overview gates them: nothing changes while [readOnly] or while a
 * request is in flight ([requestIdle] false), and each setting needs the right the agent states for it. Settings act
 * on the current session item whatever its state (D-175, D-190).
 */
internal fun agentSelectorSettings(
    overview: AgentOverview,
    viewerPubkeyHex: String?,
    readOnly: Boolean,
    requestIdle: Boolean,
): List<AgentSelectorSetting> =
    overview.body.settings.map { setting ->
        val allowed = !readOnly && overview.body.rights.allowsChange(setting, viewerPubkeyHex)
        AgentSelectorSetting(
            setting = setting,
            enabled = allowed && requestIdle,
            waits = allowed && !requestIdle && !setting.needsPath,
        )
    }

/** Navigation depth inside the composer's agent popup: Root (single agent or agent list) -> Agent -> Options. */
internal sealed interface AgentSelectorPage {
    val depth: Int

    data object Root : AgentSelectorPage {
        override val depth: Int = 0
    }

    data class Agent(
        val pubkeyHex: String,
    ) : AgentSelectorPage {
        override val depth: Int = 1
    }

    data class Options(
        val agent: String,
        val session: String?,
        val setting: String,
    ) : AgentSelectorPage {
        override val depth: Int = 2
    }
}

/** Resolved page ready for rendering against the current live [AgentSelectorEntry] list. */
internal sealed interface ResolvedAgentPage {
    val key: AgentSelectorPage

    data object Root : ResolvedAgentPage {
        override val key: AgentSelectorPage = AgentSelectorPage.Root
    }

    data class Agent(
        override val key: AgentSelectorPage.Agent,
        val entry: AgentSelectorEntry,
    ) : ResolvedAgentPage

    data class Options(
        override val key: AgentSelectorPage.Options,
        val entry: AgentSelectorEntry,
        val setting: AgentSessionSetting,
    ) : ResolvedAgentPage
}

internal fun List<AgentSelectorEntry>.resolvePage(target: AgentSelectorPage): ResolvedAgentPage? =
    when (target) {
        AgentSelectorPage.Root -> ResolvedAgentPage.Root
        is AgentSelectorPage.Agent ->
            firstOrNull { it.pubkeyHex.equals(target.pubkeyHex, ignoreCase = true) }
                ?.takeIf { size > 1 }
                ?.let { ResolvedAgentPage.Agent(target, it) }
        is AgentSelectorPage.Options ->
            resolveSetting(target.agent, target.session, target.setting)
                ?.let { (entry, setting) -> ResolvedAgentPage.Options(target, entry, setting) }
    }

internal fun List<AgentSelectorEntry>.fallbackPage(page: AgentSelectorPage): AgentSelectorPage =
    (page as? AgentSelectorPage.Options)
        ?.takeIf { size > 1 }
        ?.let { opt ->
            firstOrNull { it.pubkeyHex.equals(opt.agent, ignoreCase = true) }
                ?.let { AgentSelectorPage.Agent(it.pubkeyHex) }
        } ?: AgentSelectorPage.Root

internal fun parentPageFor(
    entries: List<AgentSelectorEntry>,
    agentPubkeyHex: String,
): AgentSelectorPage = if (entries.size > 1) AgentSelectorPage.Agent(agentPubkeyHex) else AgentSelectorPage.Root
