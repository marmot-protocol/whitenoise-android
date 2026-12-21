@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentMenuPositionProvider
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import kotlin.math.roundToInt

/**
 * While several agents work, one row says who: "Codex and Claude working", or "3 agents working" when the names do not
 * fit or more than two agents work. Tapping it opens a popup above it with each working turn and its own Stop. The
 * popup closes when fewer than two agents work, since this row then leaves; a new chat or account starts it closed.
 */
@Composable
internal fun AgentWorkingSummary(
    working: List<AgentWorkingTurn>,
    modifier: Modifier = Modifier,
    initiallyOpen: Boolean = false,
) {
    var open by remember { mutableStateOf(initiallyOpen) }
    var anchor by remember { mutableStateOf(IntRect.Zero) }
    Box(modifier) {
        AgentWorkingSummaryRow(
            names = working.map { it.name },
            open = open,
            onToggle = { open = !open },
            modifier =
                Modifier.onGloballyPositioned { coordinates ->
                    val position = coordinates.positionInWindow()
                    val x = position.x.roundToInt()
                    val y = position.y.roundToInt()
                    anchor = IntRect(x, y, x + coordinates.size.width, y + coordinates.size.height)
                },
        )
        AgentWorkingPopup(working, open, anchor = { anchor }, onDismiss = { open = false })
    }
}

/** The collapsed row: a working mark, who is working, and a chevron, at least 48 dp tall. */
@Composable
private fun AgentWorkingSummaryRow(
    names: List<String>,
    open: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(R.string.agent_working_description, listNames(names))
    val state =
        stringResource(if (open) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed)
    Surface(
        modifier = modifier.fillMaxWidth().testTag(AGENT_WORKING_SUMMARY_TAG),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier =
                Modifier
                    .defaultMinSize(minHeight = SummaryMinHeight)
                    .clip(RoundedCornerShape(Radii.md))
                    .clickable(
                        onClickLabel = stringResource(R.string.agent_working_show_stops),
                        role = Role.Button,
                        onClick = onToggle,
                    ).semantics {
                        contentDescription = description
                        stateDescription = state
                    }.padding(start = 12.dp, end = Dimens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AgentWorkingLabel(names, Modifier.weight(1f))
            DisclosureChevron(expanded = open, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Names two agents when both fit on one line, and otherwise counts the working agents. */
@Composable
private fun AgentWorkingLabel(
    names: List<String>,
    modifier: Modifier = Modifier,
) {
    val style = MaterialTheme.typography.labelLarge
    val count = pluralStringResource(R.plurals.agent_working_many, names.size, names.size)
    val named = names.takeIf { it.size == 2 }?.let { stringResource(R.string.agent_working_two, it[0], it[1]) }
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val width = constraints.maxWidth
        val label =
            remember(named, count, style, width, measurer) {
                named?.takeIf { measurer.measure(it, style, maxLines = 1, softWrap = false).size.width <= width }
                    ?: count
            }
        Text(
            text = label,
            style = style,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The popup above the row, placed like the composer's menus so it stays above the keyboard and scrolls when tall. */
@Composable
private fun AgentWorkingPopup(
    working: List<AgentWorkingTurn>,
    open: Boolean,
    anchor: () -> IntRect,
    onDismiss: () -> Unit,
) {
    val density = LocalDensity.current
    val position =
        remember(anchor, density) {
            ComposerAttachmentMenuPositionProvider(
                currentSourceBounds = anchor,
                gapPx = with(density) { Dimens.spaceXs.roundToPx() },
                edgePx = with(density) { 8.dp.roundToPx() },
            )
        }
    KeyboardSafePopup(open, onDismiss, position, bottomAnchored = position.placedAbove) {
        BoxWithConstraints {
            val maxHeight = with(density) { position.maxHeight(maxHeight.roundToPx(), 48.dp.roundToPx()).toDp() }
            AgentWorkingList(working, Modifier.heightIn(max = maxHeight))
        }
    }
}

/** A scrollable list of working agents and their individual Stops. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentWorkingList(
    working: List<AgentWorkingTurn>,
    modifier: Modifier = Modifier,
) {
    DropdownMenuGroup(
        shapes = MenuDefaults.groupShapes(),
        border = amoledOutlineBorder(),
        shadowElevation = MenuDefaults.ShadowElevation,
        modifier =
            modifier
                .widthIn(min = WorkingListMinWidth, max = WorkingListMaxWidth)
                .testTag(AGENT_WORKING_LIST_TAG)
                .exposePerformanceTestTags(),
    ) {
        Column(Modifier.fadingVerticalScroll(rememberScrollState())) {
            working.forEach { row ->
                key(row.turn.rowId) { AgentWorkingRow(row) }
            }
        }
    }
}

/** Names the worker beside the Stop for its current turn. */
@Composable
internal fun AgentWorkingRow(
    worker: AgentWorkingTurn,
    title: String = worker.name,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = SummaryMinHeight)
                .testTag(AGENT_WORKING_TAG)
                .padding(start = 12.dp, end = Dimens.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (worker.actions.canRetry) AgentRequestStatusLabel(worker.actions)
        }
        if (worker.actions.enabled) AgentStopButton(worker.actions)
    }
}

private val SummaryMinHeight = 48.dp
private val WorkingListMinWidth = 248.dp
private val WorkingListMaxWidth = 320.dp

internal const val AGENT_WORKING_SUMMARY_TAG = "agent.working.summary"
internal const val AGENT_WORKING_LIST_TAG = "agent.working.list"
