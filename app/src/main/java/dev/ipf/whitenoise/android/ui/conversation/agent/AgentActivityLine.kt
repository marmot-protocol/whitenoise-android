@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.isOpenSubagentTask
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.pageInputGuard
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * One step of the agent's work: a tool call, its thinking, a task, a notice, an error, or an
 * approval or question that is already answered. Opens in place to show the details.
 *
 * Lines are quiet by design: secondary text, no surface, colour only for failure. A running step
 * shows a small progress ring; a finished one shows nothing extra.
 */
@Composable
internal fun AgentActivityLine(
    item: AgentItem,
    modifier: Modifier = Modifier,
    actions: AgentItemActions? = null,
) {
    val stop = actions?.takeIf { it.enabled && item.isOpenSubagentTask() }
    // A warning's paragraph that no longer fits its line opens like a multi-line one; the flag stays set once it clips.
    var labelClipped by remember(item.rowId, item.title, item.text) { mutableStateOf(false) }
    var expanded by rememberSaveable(item.rowId) { mutableStateOf(false) }
    // An open line stays closable even if its label fits again after recreation or an update.
    val expandable = agentActivityExpandable(item, labelClipped) || expanded
    // An open warning or error reads in full below, so its preview leaves the line, as a failed turn's does.
    val details = rememberAgentDisclosure(item.rowId, expanded)
    val preview = item.showPreview(expanded, details)
    val title = agentActivityTitle(item).let { if (preview) it else agentDiagnosticTitle(item, it) }
    // An error the agent will retry is still in progress, so only a final one reads as a failure.
    val retrying = (item.body as? AgentItemBody.Error)?.willRetry == true
    val failed = !retrying && (item.state == AgentItemState.Failed || item.body is AgentItemBody.Error)
    Column(modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = if (expandable) AgentTappableLineMinHeight else AgentLineMinHeight)
                    .clip(MaterialTheme.shapes.small)
                    .agentDisclosure(expandable, expanded) { expanded = !expanded }
                    .padding(horizontal = Dimens.spaceXs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            val accent = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            Icon(
                imageVector = agentActivityIcon(item),
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(AgentLineIconSize),
            )
            AgentActivityLabel(
                title = title,
                subject = agentActivitySubject(item).takeIf { preview && it != title }.orEmpty(),
                monospace = agentActivityMonospace(item),
                titleColor = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                onClipped = { labelClipped = true },
                modifier = Modifier.weight(1f),
            )
            AgentActivityTrailing(item, expandable, expanded)
            if (stop != null) AgentStopButton(stop)
        }
        if (stop?.noResponse == true) {
            Box(Modifier.padding(start = AgentLineTextInset)) { AgentRequestStatusLabel(stop) }
        }
        AgentActivityDetailsReveal(expanded, details) { AgentActivityDetails(item, it.then(AgentDetailsPadding)) }
    }
}

/**
 * An open warning's or error's title. An untitled one reads "Warning" or "Error", since its details show the text in
 * full and its first line would repeat it.
 */
@Composable
private fun agentDiagnosticTitle(
    item: AgentItem,
    title: String,
): String {
    val fromText = item.title.isBlank() && (title.isBlank() || title == item.text.lineSequence().firstOrNull())
    return when {
        !fromText -> title
        item.body is AgentItemBody.Error -> stringResource(R.string.agent_error_title)
        item.body is AgentItemBody.Notice -> stringResource(R.string.agent_warning_title)
        else -> title
    }
}

/**
 * Makes a line the toggle for its details when [expandable]: one button that names Show or Hide details and reads
 * Expanded or Collapsed. Shared by activity lines and failed turn lines so both disclose the same way.
 */
@Composable
internal fun Modifier.agentDisclosure(
    expandable: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
): Modifier {
    if (!expandable) return this
    val toggleLabel =
        stringResource(if (expanded) R.string.group_system_hide_details else R.string.group_system_show_details)
    val state =
        stringResource(if (expanded) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed)
    return clickable(onClickLabel = toggleLabel, role = Role.Button, onClick = onToggle)
        .semantics { stateDescription = state }
}

/** Keep a collapsed diagnostic out of the header until its full text has faded. */
private fun AgentItem.showPreview(
    expanded: Boolean,
    details: MutableTransitionState<Boolean>?,
): Boolean = (!expanded && details?.isIdle != false) || agentDiagnosticCopyText(this) == null

/** The header can restore its preview once the last visible details have left, including on a reversal. */
@Composable
internal fun rememberAgentDisclosure(
    id: String,
    expanded: Boolean,
): MutableTransitionState<Boolean>? {
    if (!rememberConversationMotionEnabled()) return null
    return remember(id) { MutableTransitionState(expanded) }.apply { targetState = expanded }
}

/** Reveal one body in sync with [DisclosureChevron]. The outgoing controls become inert immediately. */
@Composable
internal fun AgentActivityDetailsReveal(
    expanded: Boolean,
    visibility: MutableTransitionState<Boolean>?,
    content: @Composable (Modifier) -> Unit,
) {
    if (visibility != null) {
        AnimatedVisibility(
            visibleState = visibility,
            modifier = Modifier.pageInputGuard(expanded),
            enter =
                expandVertically(
                    animationSpec = tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionOpenEasing),
                    expandFrom = Alignment.Top,
                ) + fadeIn(tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionOpenEasing)),
            exit =
                shrinkVertically(
                    animationSpec = tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionOpenEasing),
                    shrinkTowards = Alignment.Top,
                ) + fadeOut(tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionOpenEasing)),
        ) {
            content(Modifier.animateContentSize(tween(APP_MOTION_CLOSE_MILLIS, easing = AppMotionOpenEasing)))
        }
    } else if (expanded) {
        content(Modifier)
    }
}

/**
 * Single-line title followed by an ellipsized subject, set in monospace when the subject is code. [onClipped] runs when
 * either no longer fits.
 */
@Composable
private fun AgentActivityLabel(
    title: String,
    subject: String,
    monospace: Boolean,
    titleColor: Color,
    onClipped: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = titleColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (it.hasVisualOverflow) onClipped() },
        )
        if (subject.isNotEmpty()) {
            Text(
                text = subject,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (monospace) FontFamily.Monospace else null,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (it.hasVisualOverflow) onClipped() },
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

/** Progress while running, the exit status of a failed command, and the shared turning disclosure chevron. */
@Composable
private fun AgentActivityTrailing(
    item: AgentItem,
    expandable: Boolean,
    expanded: Boolean,
) {
    val runningLabel = stringResource(R.string.agent_item_running)
    if (item.state == AgentItemState.Running) {
        CircularProgressIndicator(
            modifier = Modifier.size(12.dp).semantics { contentDescription = runningLabel },
            strokeWidth = 1.5.dp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    agentFailureLabel(item)?.let { label ->
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1,
        )
    }
    if (expandable) DisclosureChevron(expanded, tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Exit-code label for a tool that exited non-zero, otherwise null. */
@Composable
private fun agentFailureLabel(item: AgentItem): String? {
    // The title already turns the error colour; the label adds only what the title cannot say.
    val exitCode = (item.body as? AgentItemBody.Tool)?.exitCode?.takeIf { it != 0L } ?: return null
    return stringResource(R.string.agent_tool_exit_code, exitCode)
}

private val AgentLineMinHeight = 32.dp

/** The kind icon at the start of an activity line; expanded details align past it. */
private val AgentLineIconSize = 16.dp
private val AgentLineTextInset = Dimens.spaceXs + AgentLineIconSize + WhiteNoiseSpacing.Related
private val AgentTappableLineMinHeight = 48.dp

/** Align expanded prose with the title in both activity and turn headers. */
internal val AgentDetailsPadding =
    Modifier.padding(start = AgentLineTextInset, top = Dimens.spaceXxs, bottom = WhiteNoiseSpacing.Related)
