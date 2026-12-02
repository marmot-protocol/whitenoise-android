@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import android.icu.text.CompactDecimalFormat
import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemCut
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import java.util.Locale

/** A token count in the viewer's language and the shortest readable form, such as "1.2K" or "340". */
@Composable
internal fun agentTokenCount(count: Long): String {
    val locale = currentLocale()
    return remember(count, locale) {
        CompactDecimalFormat.getInstance(locale, CompactDecimalFormat.CompactStyle.SHORT).format(count)
    }
}

@Composable
private fun currentLocale(): Locale = LocalConfiguration.current.locales.get(0) ?: Locale.getDefault()

/**
 * The small line under a turn: who started it and how many tokens it used, or null when the agent said neither.
 * [startedByName] is the member whose message started the turn, when that message is still loaded.
 */
@Composable
internal fun agentTurnMeta(
    item: AgentItem,
    startedByName: String?,
): String? {
    val turn = item.body as? AgentItemBody.Turn ?: return null
    val starter =
        when (turn.startedBy) {
            "user" ->
                startedByName?.let { stringResource(R.string.agent_turn_started_by_member, it) }
                    ?: stringResource(R.string.agent_turn_started_by_user)
            "agent" -> stringResource(R.string.agent_turn_started_by_agent)
            "control" -> stringResource(R.string.agent_turn_started_by_control)
            else -> null
        }
    val tokensIn = turn.inputTokens?.let { stringResource(R.string.agent_turn_tokens_in, agentTokenCount(it)) }
    val tokensOut = turn.outputTokens?.let { stringResource(R.string.agent_turn_tokens_out, agentTokenCount(it)) }
    return listOfNotNull(starter, tokensIn, tokensOut).joinToString(" · ").takeIf(String::isNotEmpty)
}

/**
 * Plain words for a notice's reason: why a request was refused, or what a core `warning` stands in for. Null when the
 * notice has no reason this app words, so the agent's own title stays.
 */
@Composable
internal fun agentNoticeReasonWords(notice: AgentItemBody.Notice): String? {
    val reason = notice.reason?.takeIf { it.isNotBlank() } ?: return null
    return when (notice.kind) {
        AgentNoticeKind.Refused -> refusedReasonWords(reason)
        AgentNoticeKind.Warning ->
            when (reason) {
                "too_large" -> stringResource(R.string.agent_warning_too_large)
                "not_delivered" -> stringResource(R.string.agent_warning_not_delivered)
                else -> null
            }
        else -> null
    }
}

@Composable
private fun refusedReasonWords(reason: String): String =
    when (reason) {
        "not_allowed" -> stringResource(R.string.agent_refused_not_allowed)
        "busy" -> stringResource(R.string.agent_refused_busy)
        "unknown_item" -> stringResource(R.string.agent_refused_unknown_item)
        "not_waiting" -> stringResource(R.string.agent_refused_not_waiting)
        "already_answered" -> stringResource(R.string.agent_refused_already_answered)
        "nothing_to_do" -> stringResource(R.string.agent_refused_nothing_to_do)
        "not_supported" -> stringResource(R.string.agent_refused_not_supported)
        "invalid" -> stringResource(R.string.agent_refused_invalid)
        "failed" -> stringResource(R.string.agent_refused_failed)
        "no_effect" -> stringResource(R.string.agent_refused_no_effect)
        "too_large" -> stringResource(R.string.agent_refused_too_large)
        "not_delivered" -> stringResource(R.string.agent_refused_not_delivered)
        else -> stringResource(R.string.agent_refused_other, reason.replace('_', ' '))
    }

/** "Retrying…" while the agent will try again, a final-failure note once it will not, null when it does not say. */
@Composable
internal fun agentErrorStatus(error: AgentItemBody.Error): String? =
    when (error.willRetry) {
        true -> stringResource(R.string.agent_error_retrying)
        false -> stringResource(R.string.agent_error_final)
        null -> null
    }

/** A notice's reason the agent gives in its own words, as a model change does. */
@Composable
internal fun agentModelChangeReason(notice: AgentItemBody.Notice): String? =
    notice.reason
        ?.takeIf { notice.kind == AgentNoticeKind.ModelChanged && it.isNotBlank() }
        ?.let { stringResource(R.string.agent_model_changed_reason, it.replace('_', ' ')) }

/** One small line for each `cut` or `left_out` mark on the item that the tool rows do not already explain. */
@Composable
internal fun AgentCutNoteLines(item: AgentItem) {
    item.cuts.forEach { AgentMeta(agentCutNote(it)) }
}

@Composable
private fun agentCutNote(cut: AgentItemCut): String {
    val count = cut.amount.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    return when {
        cut.leftOut ->
            stringResource(
                R.string.agent_cut_left_out,
                cutFieldName(cut.field),
                Formatter.formatShortFileSize(LocalContext.current, cut.amount),
            )
        cut.field == "changes" -> pluralStringResource(R.plurals.agent_cut_changes, count, count)
        cut.field == "entries" -> pluralStringResource(R.plurals.agent_cut_entries, count, count)
        cut.field == "descriptions" -> pluralStringResource(R.plurals.agent_cut_descriptions, count, count)
        cut.field == "item" ->
            stringResource(R.string.agent_cut_item, Formatter.formatShortFileSize(LocalContext.current, cut.amount))
        else -> stringResource(R.string.agent_cut_field, cutFieldName(cut.field))
    }
}

@Composable
private fun cutFieldName(field: String): String =
    when (field) {
        "text" -> stringResource(R.string.agent_cut_name_text)
        "title" -> stringResource(R.string.agent_cut_name_title)
        "command" -> stringResource(R.string.agent_cut_name_command)
        "error" -> stringResource(R.string.agent_cut_name_error)
        "input" -> stringResource(R.string.agent_cut_name_input)
        "plan" -> stringResource(R.string.agent_cut_name_plan)
        "steps" -> stringResource(R.string.agent_cut_name_steps)
        "choices" -> stringResource(R.string.agent_cut_name_choices)
        "questions" -> stringResource(R.string.agent_cut_name_questions)
        "description" -> stringResource(R.string.agent_cut_name_description)
        else -> field.humanized()
    }

private fun String.humanized(): String = replace('_', ' ').replaceFirstChar { it.uppercase() }
