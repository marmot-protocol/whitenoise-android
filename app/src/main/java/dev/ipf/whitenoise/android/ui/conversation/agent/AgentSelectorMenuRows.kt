@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * Compact header for a single-agent page: avatar, name, optional install label, concise status (plus read-only model
 * name when no interactive Model row is shown), and prompt-restriction note when restricted.
 */
@Composable
internal fun AgentSelectorHeader(
    entry: AgentSelectorEntry,
    showModelInSubtitle: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentLabAvatar(entry, AgentHeaderAvatarSize)
        // The text keeps the padding, so Stop's 48 dp target neither grows nor shrinks the header.
        Column(
            Modifier
                .weight(1f)
                .keepingTallest(entry.pubkeyHex)
                .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 2)
            entry.label?.takeIf { it.isNotBlank() }?.let { label ->
                EmojiLabel(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            val subtitle = agentSelectorSubtitle(entry, includeModel = showModelInSubtitle, includeLabel = false)
            subtitle?.let { AgentSelectorSubtitleLine(entry, it) }
            AgentPromptRestrictionNote(entry)
        }
        AgentMenuStop(entry)
    }
}

/** Prompt restriction line shown when the agent limits who may prompt it and the viewer is excluded. */
@Composable
internal fun AgentPromptRestrictionNote(
    entry: AgentSelectorEntry,
    modifier: Modifier = Modifier,
) {
    val holders = entry.promptHolders ?: return
    val text =
        if (holders.isEmpty()) {
            stringResource(R.string.agent_prompt_nobody, entry.name)
        } else {
            pluralStringResource(R.plurals.agent_prompt_restricted, holders.size, listNames(holders), entry.name)
        }
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** An agent's settings entry with its own Stop and mention toggle on the first menu page. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorSummaryRow(
    entry: AgentSelectorEntry,
    position: Pair<Int, Int>,
    onClick: () -> Unit,
    onTarget: (() -> Unit)? = null,
) {
    DropdownMenuItem(
        text = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AgentSummaryLabel(entry, Modifier.weight(1f))
                AgentMenuStop(entry)
                if (onTarget != null) AgentSummaryMentionButton(entry, onTarget)
                Icon(
                    painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        onClick = onClick,
        leadingIcon = { AgentLabAvatar(entry, AgentHeaderAvatarSize) },
        shape = MenuDefaults.itemShape(position.first, position.second).shape,
        colors = MenuDefaults.selectableItemColors(),
        modifier = Modifier.testTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.${entry.pubkeyHex}"),
    )
}

/** Shows the agent name and current status in its settings entry. */
@Composable
private fun AgentSummaryLabel(
    entry: AgentSelectorEntry,
    modifier: Modifier,
) {
    val subtitle = agentSelectorSubtitle(entry, includeModel = true)
    Column(modifier.keepingTallest(entry.pubkeyHex), verticalArrangement = Arrangement.Center) {
        EmojiLabel(
            entry.name,
            style = MaterialTheme.typography.titleSmall,
            color = if (entry.targeted) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            maxLines = 2,
        )
        subtitle?.let { AgentSelectorSubtitleLine(entry, it) }
    }
}

/** The line under an agent's name. It wraps rather than cut off a model or version beside the row's buttons. */
@Composable
private fun AgentSelectorSubtitleLine(
    entry: AgentSelectorEntry,
    line: AgentOptionText,
) {
    Text(
        line.shown,
        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
        color =
            if (entry.status == AgentStatus.WaitingForYou) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        textAlign = LocalLayoutDirection.current.leadingTextAlign,
        maxLines = AGENT_SUBTITLE_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.speakingExactValue(line.shown, line.exact),
    )
}

/** Checked state names the saved default and stays on the root page when tapped. */
@Composable
private fun AgentSummaryMentionButton(
    entry: AgentSelectorEntry,
    onTarget: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.agent_selector_mention_agent, entry.name)
    IconToggleButton(
        checked = entry.targeted,
        onCheckedChange = { onTarget() },
        modifier =
            Modifier
                .size(48.dp)
                .testTag("$AGENT_SELECTOR_AGENT_MENTION_TAG_PREFIX.${entry.pubkeyHex}")
                .semantics { contentDescription = label },
        colors =
            IconButtonDefaults.iconToggleButtonColors(
                contentColor = colors.onSurfaceVariant,
                checkedContainerColor = Color.Transparent,
                checkedContentColor = colors.primary,
            ),
    ) {
        val ring = if (entry.targeted) Modifier.border(1.dp, colors.primary, CircleShape) else Modifier
        Box(Modifier.size(32.dp).then(ring), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_alternate_email),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** One quick-setting or action row inside the composer agent popup. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorRow(
    @DrawableRes icon: Int,
    label: String,
    value: AgentOptionText?,
    position: Pair<Int, Int>,
    enabled: Boolean,
    onClick: (() -> Unit)?,
    leadingSlotSize: Dp = AgentRowIconSize,
) {
    val colors = MenuDefaults.selectableItemColors()
    val valueOnly = enabled && onClick == null
    DropdownMenuItem(
        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = { onClick?.invoke() },
        leadingIcon = {
            if (leadingSlotSize > AgentRowIconSize) {
                Box(Modifier.size(leadingSlotSize), contentAlignment = Alignment.Center) {
                    Icon(painterResource(icon), null, Modifier.size(AgentRowIconSize))
                }
            } else {
                Icon(painterResource(icon), null, Modifier.size(AgentRowIconSize))
            }
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                value?.let {
                    Text(
                        it.shown,
                        style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Content),
                        color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current,
                        textAlign = LocalLayoutDirection.current.trailingTextAlign,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = AgentValueMaxWidth).speakingExactValue(it.shown, it.exact),
                    )
                }
                if (onClick != null) Icon(painterResource(R.drawable.ic_chevron_right), null, Modifier.size(18.dp))
            }
        },
        enabled = enabled && onClick != null,
        shape = MenuDefaults.itemShape(position.first, position.second).shape,
        colors =
            if (valueOnly) {
                colors.copy(
                    disabledTextColor = colors.textColor,
                    disabledLeadingIconColor = colors.leadingIconColor,
                )
            } else {
                colors
            },
    )
}

/** Group-chat targeting toggle: mentions this agent on subsequent messages, or clears targeting when checked. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorTargetRow(
    targeted: Boolean,
    position: Pair<Int, Int>,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        selected = targeted,
        onClick = onClick,
        text = { Text(stringResource(R.string.agent_selector_target), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shapes = MenuDefaults.itemShape(position.first, position.second),
        modifier =
            Modifier.testTag(AGENT_SELECTOR_TARGET_ROW_TAG).semantics {
                role = Role.Checkbox
                toggleableState = ToggleableState(targeted)
            },
        leadingIcon = { Icon(painterResource(R.drawable.ic_alternate_email), null, Modifier.size(24.dp)) },
        selectedLeadingIcon = { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(24.dp)) },
        colors = MenuDefaults.selectableItemColors(),
    )
}

/** Back header for an agent's drill-in controls page inside a multi-agent popup. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorBackHeader(
    entry: AgentSelectorEntry,
    showModelInSubtitle: Boolean,
    totalRows: Int,
    onBack: () -> Unit,
) {
    DropdownMenuItem(
        text = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).keepingTallest(entry.pubkeyHex), verticalArrangement = Arrangement.Center) {
                    EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                    agentSelectorSubtitle(entry, includeModel = showModelInSubtitle)
                        ?.let { AgentSelectorSubtitleLine(entry, it) }
                }
                AgentMenuStop(entry)
            }
        },
        onClick = onBack,
        leadingIcon = {
            Icon(
                painterResource(R.drawable.ic_arrow_back),
                stringResource(R.string.back),
                Modifier.size(24.dp),
            )
        },
        shape = MenuDefaults.itemShape(0, totalRows.coerceAtLeast(1)).shape,
        colors = MenuDefaults.selectableItemColors(),
    )
    AgentPromptRestrictionNote(
        entry,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/** Footer card opening Agent details, by one name whether it opens one agent's page or the overview of several. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorDetailsGroup(
    groupIndex: Int,
    groupCount: Int,
    onDetails: () -> Unit,
    leadingSlotSize: Dp = AgentRowIconSize,
) {
    DropdownMenuGroup(
        shapes = MenuDefaults.groupShape(groupIndex, groupCount),
        border = amoledOutlineBorder(),
        shadowElevation = MenuDefaults.ShadowElevation,
    ) {
        AgentSelectorRow(
            icon = R.drawable.ic_info,
            label = stringResource(R.string.agent_selector_details),
            value = null,
            position = 0 to 1,
            enabled = true,
            onClick = onDetails,
            leadingSlotSize = leadingSlotSize,
        )
    }
}

/**
 * Concise subtitle combining optional install label, status (or Loading), and the agent's model when [includeModel]
 * asks for it, with the model's exact id for TalkBack. An agent that has been read and named no model says so instead
 * of leaving it out. A pending or unanswered Stop replaces the whole line. Beside a Stop only TalkBack still says that
 * the agent is working, which leaves the short line to the model and its version.
 */
@Composable
internal fun agentSelectorSubtitle(
    entry: AgentSelectorEntry,
    includeModel: Boolean,
    includeLabel: Boolean = true,
): AgentOptionText? {
    entry.stop?.stopStatusText()?.let { return AgentOptionText(it) }
    val labelText = entry.label?.takeIf { includeLabel && it.isNotBlank() }
    val statusText =
        (entry.status?.selectorLabel ?: R.string.agent_selector_loading.takeIf { entry.loading })
            ?.let { stringResource(it) }
    val modelText =
        when {
            !includeModel -> null
            entry.modelValue == null && !entry.loading -> stringResource(R.string.agent_selector_model_not_reported)
            else -> entry.modelValue
        }
    val stopSaysWorking =
        entry.stop != null && entry.status == AgentStatus.Working && modelText != null
    val parts = listOfNotNull(labelText, statusText.takeUnless { stopSaysWorking }, modelText)
    val spoken = listOfNotNull(statusText.takeIf { stopSaysWorking }, entry.modelId.takeIf { includeModel })
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let {
        AgentOptionText(it, spoken.takeIf(List<String>::isNotEmpty)?.joinToString(", "))
    }
}

/** The note under a setting's choices: that they are only suggestions, or that the agent has shared none. */
internal val AgentSessionSetting.choiceNotice: Int?
    get() =
        when {
            suggested -> R.string.agent_setting_suggestions
            options.isEmpty() -> R.string.agent_setting_no_choices
            else -> null
        }

internal val AgentSessionSetting.icon: Int
    get() = if (id == AGENT_MODEL_SETTING_ID) R.drawable.ic_memory else R.drawable.ic_tune

internal const val AGENT_SELECTOR_AGENT_MENTION_TAG_PREFIX = "composer.agent.menu.mention"
internal const val AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX = "composer.agent.menu.open"
internal val AgentHeaderAvatarSize = 32.dp
internal val AgentRowIconSize = 24.dp
private val AgentValueMaxWidth = 140.dp

/** Wrapped lines follow the row, not their own words: a model name reads left to right in every language. */
private val LayoutDirection.leadingTextAlign: TextAlign
    get() = if (this == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left
private val LayoutDirection.trailingTextAlign: TextAlign
    get() = if (this == LayoutDirection.Rtl) TextAlign.Left else TextAlign.Right

/** Enough lines for "No response yet. Try again." beside the buttons at double font scale. */
private const val AGENT_SUBTITLE_MAX_LINES = 4
