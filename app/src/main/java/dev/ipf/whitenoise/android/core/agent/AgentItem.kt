package dev.ipf.whitenoise.android.core.agent

import androidx.compose.runtime.Immutable
import dev.ipf.marmotkit.AgentItemStateFfi

/**
 * One marmot-agents item at the latest version MDK holds: a turn, a tool call, an approval and so on.
 *
 * MDK keeps one timeline row per item at its first event and applies every later version there, so
 * [rowId] (the row's message id) stays the same while the agent updates the item. [body] holds the
 * type-specific `fields`; [text] is the item's plain rendering.
 */
@Immutable
data class AgentItem(
    val rowId: String,
    val agentPubkeyHex: String,
    val version: Long,
    val state: AgentItemState,
    val title: String,
    val text: String,
    val itemId: String,
    val session: String?,
    val turn: String?,
    val body: AgentItemBody,
    /** Full output length when the agent cut a command's output to fit the 64 KB limit. */
    val outputCutLength: Long? = null,
    /** How many file diffs the agent left out to fit the 64 KB limit. */
    val diffsCut: Int = 0,
    /** Every other `cut` and `left_out` mark the agent put on the item, other than output and diffs. */
    val cuts: List<AgentItemCut> = emptyList(),
    /** The chat message that started this turn, as MDK reports it from the turn's `started_by` tag. */
    val startedByMessageId: String? = null,
    val firstEventMissing: Boolean = false,
    /** The harness the agent runs, such as `codex`, as the agent names it. */
    val harness: String = "",
    /** MDK's timeline position for this row. */
    val timelineAt: ULong = 0uL,
    /** The group epoch this row came from, or null when MDK does not know it. */
    val sourceEpoch: ULong? = null,
    /** Whether this row came from a group message, rather than only from this device. */
    val fromGroupMessage: Boolean = false,
    /** The unix second at which this row disappears, or null when it stays. MDK can still hold it for a while after. */
    val expiresAt: ULong? = null,
) {
    /** Whether this row has disappeared by [nowSeconds]. */
    fun isExpired(nowSeconds: ULong): Boolean = expiresAt?.let { it <= nowSeconds } == true
}

/** An item's state, as MDK reports it. */
enum class AgentItemState {
    Running,
    Waiting,
    Done,
    Failed,
    Declined,
    Cancelled,
    ;

    /** True while the item can still change on its own: running, or waiting for a person. */
    val isOpen: Boolean get() = this == Running || this == Waiting

    companion object {
        /** Maps MDK's state onto the app's. */
        fun of(state: AgentItemStateFfi): AgentItemState =
            when (state) {
                AgentItemStateFfi.RUNNING -> Running
                AgentItemStateFfi.WAITING -> Waiting
                AgentItemStateFfi.DONE -> Done
                AgentItemStateFfi.FAILED -> Failed
                AgentItemStateFfi.DECLINED -> Declined
                AgentItemStateFfi.CANCELLED -> Cancelled
            }
    }
}

/** The type-specific part of an item, one case per marmot-agents item type. */
@Immutable
sealed interface AgentItemBody {
    /** A turn: the agent's work on one request, with how long it took once it ends. */
    data class Turn(
        val durationMs: Long?,
        /** Who started it, as the agent says: `user`, `agent` or `control`. */
        val startedBy: String? = null,
        val inputTokens: Long? = null,
        val outputTokens: Long? = null,
    ) : AgentItemBody

    /** The agent's visible thinking; the text is the item's plain rendering. */
    data object Reasoning : AgentItemBody

    /** A tool call: a command, an edit, a read, a search and so on. */
    data class Tool(
        val kind: AgentToolKind,
        val command: String? = null,
        val cwd: String? = null,
        val exitCode: Long? = null,
        val durationMs: Long? = null,
        val output: String? = null,
        val changes: List<AgentFileChange> = emptyList(),
        val query: String? = null,
        val path: String? = null,
        val inputJson: String? = null,
        val error: String? = null,
    ) : AgentItemBody

    /** The agent asks before it acts, offering its own choices. */
    data class Approval(
        val choices: List<AgentApprovalChoice>,
        val answeredChoiceId: String?,
    ) : AgentItemBody

    /** The agent asks one or more questions, with options and optionally typed text. */
    data class Question(
        val answerViaMessage: Boolean,
        val questions: List<AgentQuestion>,
        val answers: List<AgentQuestionAnswer>?,
    ) : AgentItemBody

    /** The agent's plan or to-do list. */
    data class Plan(
        val text: String?,
        val entries: List<AgentPlanEntry>,
    ) : AgentItemBody

    /** Work handed to a subagent. */
    data class Task(
        val description: String?,
        val kind: String? = null,
    ) : AgentItemBody

    /** Something the agent reports, such as a retry, a warning or a refused request. */
    data class Notice(
        val kind: AgentNoticeKind,
        val durationMs: Long?,
        val reason: String?,
    ) : AgentItemBody

    /** A failure the agent reports, with the harness's error code when it gives one. */
    data class Error(
        val code: Long?,
        /** The request the failure answers, when the agent names one. */
        val request: String? = null,
        /** True while the agent will try again, false once it has given up, null when it does not say. */
        val willRetry: Boolean? = null,
    ) : AgentItemBody

    /**
     * The start of a session, with settings such as the model, the harness's version, the session's title and who may
     * prompt and approve.
     */
    data class Session(
        val settings: List<AgentSessionSetting>,
        val actions: List<AgentSessionAction> = emptyList(),
        val commands: List<AgentSessionCommand> = emptyList(),
        val harnessVersion: String? = null,
        val title: String? = null,
        val rights: AgentSessionRights? = null,
        /** The owner's optional name for this install, such as "laptop", to tell two installs of one harness apart. */
        val label: String? = null,
        val filesIn: AgentFilesIn? = null,
        /** A prompt joins the current turn when the agent reports mid_turn: fold. */
        val foldsPromptsIntoActiveTurn: Boolean = false,
    ) : AgentItemBody

    /** A type this app does not know yet. The row falls back to the plain rendering. */
    data class Unknown(
        val type: String,
    ) : AgentItemBody
}

/** What the current session says the agent can read. A missing or unknown value stays unknown. */
enum class AgentFilesIn {
    None,
    Images,
    Any,
    ;

    companion object {
        /** Maps the wire `files_in` value to its entry, or null when missing or unknown. */
        internal fun parse(value: String?): AgentFilesIn? =
            when (value) {
                "none" -> None
                "images" -> Images
                "any" -> Any
                else -> null
            }
    }
}

enum class AgentToolKind {
    Command,
    Edit,
    Read,
    Search,
    Fetch,
    Mcp,
    Subagent,
    Other,
    ;

    companion object {
        /**
         * Maps a wire kind such as `command` or `mcp` to its entry, falling back to [Other] for unknown or missing
         * kinds.
         */
        fun parse(value: String?): AgentToolKind = entries.firstOrNull { it.name.lowercase() == value } ?: Other
    }
}

@Immutable
data class AgentFileChange(
    val path: String,
    val diff: String,
    val kind: String?,
)

@Immutable
data class AgentApprovalChoice(
    val id: String,
    val label: String,
    val allows: Boolean,
    val labelTruncated: Boolean = false,
)

@Immutable
data class AgentQuestion(
    val id: String,
    val header: String?,
    val text: String,
    val options: List<AgentQuestionOption>,
    val multiple: Boolean,
    val allowText: Boolean,
    val secret: Boolean,
)

@Immutable
data class AgentQuestionOption(
    val id: String,
    val label: String,
    val description: String?,
)

@Immutable
data class AgentQuestionAnswer(
    val questionId: String,
    val optionIds: List<String>,
    val text: String?,
) {
    override fun toString(): String {
        val safeText = if (text == null) "null" else "<redacted>"
        return "AgentQuestionAnswer(questionId=$questionId, optionIds=$optionIds, text=$safeText)"
    }
}

enum class AgentPlanEntryState { Pending, Running, Done }

@Immutable
data class AgentPlanEntry(
    val text: String,
    val state: AgentPlanEntryState,
)

enum class AgentNoticeKind {
    Compaction,
    Waiting,
    Retry,
    Warning,
    ModelChanged,
    CommandOutput,
    Refused,
    Other,
    ;

    companion object {
        /**
         * Maps a wire notice kind such as `model_changed` to its entry, falling back to [Other] for unknown or missing
         * kinds.
         */
        fun parse(value: String?): AgentNoticeKind =
            when (value) {
                "compaction" -> Compaction
                "waiting" -> Waiting
                "retry" -> Retry
                "warning" -> Warning
                "model_changed" -> ModelChanged
                "command_output" -> CommandOutput
                "refused" -> Refused
                else -> Other
            }
    }
}

@Immutable
data class AgentSessionSetting(
    val id: String,
    val label: String,
    val value: String?,
    val options: List<String> = emptyList(),
    /** True when changing it needs the right to approve rather than the right to prompt. */
    val approve: Boolean = false,
    /** True when [options] are the app's suggestions because the agent published no list of its own. */
    val suggested: Boolean = false,
    /**
     * The owner's key for an owner-only control the session names an owner for; null otherwise, including an
     * owner-only control in a session that does not name its owner, which keeps its [approve] gate.
     */
    val requiredOwner: String? = null,
    /** Optional human-readable labels keyed by wire option values (marmot-agents D-201). */
    val optionLabels: Map<String, String> = emptyMap(),
    /** The harness of the session that has this setting, since two harnesses can mean different things by one value. */
    val harness: String = "",
) {
    /** Model names are resolved over the whole list, so two ids of one list never look the same. */
    private val modelNames: Map<String, String> =
        if (id == AGENT_MODEL_SETTING_ID) agentModelNames(options + listOfNotNull(value), optionLabels) else emptyMap()

    /**
     * What the app shows for a wire option [optionValue]: the agent's own label, else a short model name for the
     * model, else the sanitized wire value.
     */
    fun displayOption(optionValue: String): String = modelNames[optionValue] ?: labelOrWireValue(optionValue)

    /** Human-readable display label for the current [value], or null when unset. */
    val displayValue: String? get() = value?.let(::displayOption)

    /**
     * The exact id behind a model shown by another name, or null when [displayOption] already shows it. Spaces at
     * its ends, which would not show, count as another name and are written as their codes.
     */
    fun exactModelId(optionValue: String): String? {
        val exact = exactAgentModelId(optionValue)
        return exact.takeIf { id == AGENT_MODEL_SETTING_ID && it != displayOption(optionValue) }
    }

    /**
     * Plain fallback summary sent in [AgentRequest.Set.words] for [optionValue]. It goes to the agent, so it names the
     * agent's own label or the wire value and never a name the app made up.
     */
    fun requestSummary(optionValue: String): String = "$label · ${labelOrWireValue(optionValue)}"

    private fun labelOrWireValue(optionValue: String): String {
        val label = optionLabels[optionValue]
        return label ?: AgentItemSanitizer.singleLine(optionValue, MAX_AGENT_PATH_LENGTH)
    }
}

/**
 * Who in the chat may prompt and who may approve, as the agent states it. Only the agent enforces its rights, so an app
 * uses this to show who may act and never to grant or deny anything.
 */
@Immutable
data class AgentSessionRights(
    val prompt: AgentRightHolders,
    val approve: AgentRightHolders,
)

/** Who holds one right: everyone in the chat, or the listed members by their keys in hex. */
@Immutable
sealed interface AgentRightHolders {
    data object Everyone : AgentRightHolders

    data class Members(
        val keys: List<String>,
    ) : AgentRightHolders

    /** True when [pubkeyHex] holds the right. */
    fun includes(pubkeyHex: String): Boolean =
        when (this) {
            Everyone -> true
            is Members -> keys.any { it.equals(pubkeyHex, ignoreCase = true) }
        }
}

@Immutable
data class AgentSessionAction(
    val id: String,
    val label: String,
    val description: String?,
)

@Immutable
data class AgentSessionCommand(
    val name: String,
    val hint: String,
    val description: String?,
)
