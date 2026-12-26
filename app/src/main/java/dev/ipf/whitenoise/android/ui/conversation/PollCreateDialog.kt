package dev.ipf.whitenoise.android.ui.conversation

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MAX_POLL_DEADLINE_SECONDS
import dev.ipf.whitenoise.android.state.MAX_POLL_OPTIONS
import dev.ipf.whitenoise.android.state.POLL_DAY_SECONDS
import dev.ipf.whitenoise.android.state.POLL_FIVE_MINUTES_SECONDS
import dev.ipf.whitenoise.android.state.POLL_HOUR_SECONDS
import dev.ipf.whitenoise.android.state.POLL_WEEK_SECONDS
import dev.ipf.whitenoise.android.state.retainedPollVotes
import dev.ipf.whitenoise.android.state.snapshotReply
import dev.ipf.whitenoise.android.state.startPoll
import dev.ipf.whitenoise.android.ui.common.ProseTextField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.composer.composerExplanation
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import java.util.Locale

/**
 * Shows the poll dialog for [controller]'s chat until [onClose], filled in with the chat's oldest unsent poll if any.
 * Posting closes it at once, because the poll is then in the chat as Pending. The unsent poll is forgotten when the
 * user posts or cancels what was opened, but not when another poll fails meanwhile.
 */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun PollCreateHost(
    controller: ConversationController,
    onClose: () -> Unit,
) {
    val polls = remember(controller) { controller.retainedPollVotes() }
    val unsent = remember(polls) { polls.unsentPolls.firstOrNull() }

    fun forgetOpened() {
        unsent?.let { polls.unsentPolls.remove(it) }
    }
    // Fields saved for another poll must not fill in this one, which would then be forgotten without being shown.
    // They can also be saved while the dialog closes after a post, and another unsent poll may read the same.
    key(unsent?.token) {
        PollCreateDialog(
            draft = unsent?.draft ?: PollDraft(),
            onDismiss = {
                forgetOpened()
                onClose()
            },
            onSubmit = { draft ->
                // The reply is captured at submit, so a later selection is neither sent nor cleared.
                val send = controller.startPoll(draft, controller.snapshotReply())
                if (send != null) {
                    forgetOpened()
                    controller.appState.launchMutation { send() }
                }
                send != null
            },
        )
    }
}

/**
 * Edits a poll starting from [draft]; MDK remains the only owner of published poll state. [onSubmit] returns whether
 * it took the poll, which closes the dialog. Otherwise the draft stays open.
 */
@Composable
@Suppress("FunctionNaming", "LongMethod") // Dialog owns the draft and submit callback.
internal fun PollCreateDialog(
    onDismiss: () -> Unit,
    onSubmit: (PollDraft) -> Boolean,
    draft: PollDraft = PollDraft(),
    viewportInsets: WindowInsets? = null,
) {
    val question = rememberTextFieldState(draft.question)
    var options by rememberSaveable(
        stateSaver =
            listSaver(
                save = { fields -> fields.map { it.text.toString() } },
                restore = { values -> values.map { TextFieldState(it) } },
            ),
    ) {
        mutableStateOf(draft.options.map { TextFieldState(it) })
    }
    var multiple by rememberSaveable { mutableStateOf(draft.multiple) }
    var presetDurationSeconds by rememberSaveable { mutableStateOf(draft.deadline.presetSeconds) }
    var customSelected by rememberSaveable { mutableStateOf(draft.deadline.customSelected) }
    val customValue = rememberTextFieldState(draft.deadline.customValue)
    var customUnitIndex by rememberSaveable { mutableStateOf(draft.deadline.customUnit.ordinal) }
    val deadlineSelection =
        PollDeadlineSelection(
            presetSeconds = presetDurationSeconds,
            customSelected = customSelected,
            customValue = customValue.text.toString(),
            customUnit = PollDurationUnit.entries[customUnitIndex],
        )
    // Set once the poll is taken, so a second tap while the dialog closes cannot post it again.
    var submitted by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf<PollDraftIssue?>(null) }
    val questionText = question.text.toString()
    val optionTexts = options.map { it.text.toString() }
    LaunchedEffect(questionText, optionTexts) { issue = null }
    var deadlineAttempted by remember { mutableStateOf(false) }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        modifier =
            Modifier
                .composed { windowInsetsPadding(viewportInsets ?: WindowInsets.safeDrawing.union(WindowInsets.ime)) }
                .exposePerformanceTestTags(),
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.poll_create)) },
        text = {
            PollCreateForm(
                question = question,
                options = options,
                multiple = multiple,
                deadlineSelection = deadlineSelection,
                customDuration = customValue,
                enabled = !submitted,
                issue = issue,
                deadlineIssue =
                    if (deadlineSelection.customSelected &&
                        (deadlineAttempted || deadlineSelection.customValue.isNotBlank())
                    ) {
                        validatePollDeadlineSelection(deadlineSelection).issue
                    } else {
                        null
                    },
                onRemoveOption = { index ->
                    options = options.filterIndexed { i, _ -> i != index }
                    issue = null
                },
                onAddOption = {
                    options = options + TextFieldState()
                    issue = null
                },
                onMultipleChange = { multiple = it },
                onDeadlineChange = {
                    presetDurationSeconds = it.presetSeconds
                    customSelected = it.customSelected
                    customUnitIndex = it.customUnit.ordinal
                },
            )
        },
        confirmButton = {
            WhiteNoiseCompactButton(
                enabled = !submitted,
                onClick = {
                    if (submitted) return@WhiteNoiseCompactButton
                    val edited =
                        PollDraft(
                            question = question.text.toString(),
                            options = options.map { it.text.toString() },
                            multiple = multiple,
                            deadline = deadlineSelection,
                        )
                    issue = validatePollDraft(edited.question, edited.options).issue
                    deadlineAttempted = true
                    if (issue != null || validatePollDeadlineSelection(deadlineSelection).issue != null) {
                        return@WhiteNoiseCompactButton
                    }
                    submitted = onSubmit(edited)
                    if (submitted) dismiss()
                },
            ) { Text(stringResource(R.string.poll_submit)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !submitted) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** The error to show beneath the question, or null when the question is not what stopped the draft. */
@StringRes
private fun PollDraftIssue.questionMessage(): Int? =
    when (this) {
        PollDraftIssue.QUESTION_HAS_PRIVATE_KEY -> R.string.send_private_key_blocked
        PollDraftIssue.MISSING_QUESTION -> R.string.poll_enter_question
        PollDraftIssue.QUESTION_TOO_LONG -> R.string.poll_question_too_long
        else -> null
    }

/** The error to show beneath the options, or null when the options are not what stopped the draft. */
@StringRes
private fun PollDraftIssue.optionMessage(): Int? =
    when (this) {
        PollDraftIssue.OPTION_HAS_PRIVATE_KEY -> R.string.send_private_key_blocked
        PollDraftIssue.TOO_FEW_OPTIONS -> R.string.poll_add_two_options
        PollDraftIssue.OPTION_TOO_LONG -> R.string.poll_option_too_long
        PollDraftIssue.DUPLICATE_OPTION -> R.string.poll_duplicate_option
        else -> null
    }

/** Keeps the poll draft controls scrollable inside the dialog and in compact windows. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongParameterList", "LongMethod") // Form keeps all draft fields in one scrollable panel.
internal fun PollCreateForm(
    question: TextFieldState,
    options: List<TextFieldState>,
    multiple: Boolean,
    deadlineSelection: PollDeadlineSelection,
    customDuration: TextFieldState,
    enabled: Boolean,
    issue: PollDraftIssue? = null,
    deadlineIssue: PollDeadlineIssue? = null,
    onRemoveOption: (Int) -> Unit,
    onAddOption: () -> Unit,
    onMultipleChange: (Boolean) -> Unit,
    onDeadlineChange: (PollDeadlineSelection) -> Unit,
) {
    Column(
        Modifier.testTag("poll.create.form").fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val questionIssue = issue?.questionMessage()?.let { stringResource(it) }
        ProseTextField(
            state = question,
            label = { Text(stringResource(R.string.poll_question)) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            enabled = enabled,
            errorMessage = questionIssue,
        )
        if (questionIssue != null) {
            Text(
                questionIssue,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        options.forEachIndexed { index, field ->
            key(field) {
                Row {
                    ProseTextField(
                        state = field,
                        label = { Text(stringResource(R.string.poll_option, index + 1)) },
                        containerModifier = Modifier.weight(1f),
                        singleLine = true,
                        enabled = enabled,
                    )
                    if (index >= 2) {
                        IconButton(onClick = { onRemoveOption(index) }, enabled = enabled) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.poll_remove_option, index + 1),
                            )
                        }
                    }
                }
            }
        }
        val optionIssue = issue?.optionMessage()
        if (optionIssue != null) {
            Text(
                stringResource(optionIssue),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (options.size < MAX_POLL_OPTIONS) {
            TextButton(
                onClick = onAddOption,
                enabled = enabled,
                modifier =
                    Modifier.explainOnLongPress(
                        composerExplanation(R.string.poll_add_option, R.string.explanation_poll_add_option),
                    ),
            ) {
                Text(stringResource(R.string.poll_add_option))
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            WhiteNoiseFilterChip(
                selected = !multiple,
                onClick = { onMultipleChange(false) },
                modifier =
                    Modifier.explainOnLongPress(
                        composerExplanation(R.string.poll_single_choice, R.string.explanation_poll_single_choice),
                    ),
                label = { Text(stringResource(R.string.poll_single_choice)) },
                enabled = enabled,
            )
            WhiteNoiseFilterChip(
                selected = multiple,
                onClick = { onMultipleChange(true) },
                modifier =
                    Modifier.explainOnLongPress(
                        composerExplanation(R.string.poll_multiple_choice, R.string.explanation_poll_multiple_choice),
                    ),
                label = { Text(stringResource(R.string.poll_multiple_choice)) },
                enabled = enabled,
            )
        }
        PollDeadlineChoices(deadlineSelection, customDuration, enabled, deadlineIssue, onDeadlineChange)
    }
}

/** Lets the creator choose a preset or a validated custom duration. */
@Composable
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming", "LongMethod") // The picker keeps its preset and custom controls together.
private fun PollDeadlineChoices(
    selection: PollDeadlineSelection,
    customDuration: TextFieldState,
    enabled: Boolean,
    issue: PollDeadlineIssue?,
    onSelect: (PollDeadlineSelection) -> Unit,
) {
    Text(stringResource(R.string.poll_deadline))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(
            null to R.string.poll_no_deadline,
            POLL_FIVE_MINUTES_SECONDS to R.string.poll_duration_5_minutes,
            POLL_HOUR_SECONDS to R.string.poll_duration_1_hour,
            POLL_DAY_SECONDS to R.string.poll_duration_1_day,
            POLL_WEEK_SECONDS to R.string.poll_duration_1_week,
            MAX_POLL_DEADLINE_SECONDS to R.string.poll_30_days,
        ).forEach { (duration, label) ->
            WhiteNoiseFilterChip(
                selected = !selection.customSelected && selection.presetSeconds == duration,
                onClick = { onSelect(selection.copy(presetSeconds = duration, customSelected = false)) },
                label = {
                    Text(
                        stringResource(label),
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    )
                },
                enabled = enabled,
            )
        }
        WhiteNoiseFilterChip(
            selected = selection.customSelected,
            onClick = { onSelect(selection.copy(customSelected = true)) },
            label = { Text(stringResource(R.string.poll_custom_time)) },
            enabled = enabled,
        )
    }
    if (selection.customSelected) {
        WhiteNoiseTextField(
            state = customDuration,
            label = { Text(stringResource(R.string.poll_custom_duration)) },
            modifier = Modifier.fillMaxWidth().testTag("poll-custom-duration"),
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            enabled = enabled,
            errorMessage = if (issue != null) stringResource(R.string.poll_custom_duration_error) else null,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            PollDurationUnit.entries.forEach { unit ->
                WhiteNoiseFilterChip(
                    selected = selection.customUnit == unit,
                    onClick = { onSelect(selection.copy(customUnit = unit)) },
                    label = { Text(stringResource(unit.labelRes)) },
                    enabled = enabled,
                )
            }
        }
        if (issue != null) {
            Text(
                stringResource(R.string.poll_custom_duration_error),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
            )
        } else {
            val duration = validatePollDeadlineSelection(selection).durationSeconds
            if (duration != null) {
                val locale = LocalConfiguration.current.locales[0]
                Text(
                    stringResource(R.string.poll_custom_preview, formatPollDuration(duration, locale)),
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                )
            }
        }
        TextButton(
            onClick = { onSelect(selection.copy(customSelected = false)) },
            enabled = enabled,
        ) { Text(stringResource(R.string.poll_cancel_custom_time)) }
    }
}

/** Formats the selected duration in full localized units without starting its countdown. */
private fun formatPollDuration(
    seconds: Long,
    locale: Locale,
): String {
    var remaining = seconds
    val measures =
        listOf(
            MeasureUnit.DAY to POLL_DAY_SECONDS,
            MeasureUnit.HOUR to POLL_HOUR_SECONDS,
            MeasureUnit.MINUTE to PollDurationUnit.MINUTES.seconds,
            MeasureUnit.SECOND to 1L,
        ).mapNotNull { (unit, unitSeconds) ->
            val count = remaining / unitSeconds
            remaining %= unitSeconds
            if (count > 0L) Measure(count, unit) else null
        }
    val formatter = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE)
    return formatter.formatMeasures(*measures.toTypedArray())
}
