@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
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
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AgentLabAvatar(entry, AgentHeaderAvatarSize)
        Column {
            EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            entry.label?.takeIf { it.isNotBlank() }?.let { label ->
                EmojiLabel(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            val subtitle = agentSelectorSubtitle(entry, includeModel = showModelInSubtitle, includeLabel = false)
            subtitle?.let { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall,
                    color =
                        if (entry.status == AgentStatus.WaitingForYou) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AgentPromptRestrictionNote(entry)
        }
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

/**
 * One compact scannable row per agent in a multi-agent chat, showing avatar, name and status·model. With [onTarget],
 * tapping the row picks the agent the viewer's messages mention (or clears it when already picked) and the trailing
 * arrow is its own button that opens the agent's page; without it, the whole row opens the page.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorSummaryRow(
    entry: AgentSelectorEntry,
    position: Pair<Int, Int>,
    onClick: () -> Unit,
    onTarget: (() -> Unit)? = null,
) {
    val avatar: @Composable () -> Unit = { AgentLabAvatar(entry, AgentHeaderAvatarSize) }
    val rowTag = Modifier.testTag("$AGENT_SELECTOR_AGENT_ROW_TAG_PREFIX.${entry.pubkeyHex}")
    if (onTarget == null) {
        DropdownMenuItem(
            text = { AgentSummaryLabel(entry) { AgentSummaryChevron(description = null) } },
            onClick = onClick,
            leadingIcon = avatar,
            shape = MenuDefaults.itemShape(position.first, position.second).shape,
            colors = MenuDefaults.selectableItemColors(),
            modifier = rowTag,
        )
        return
    }
    val targetLabel = stringResource(R.string.agent_selector_target)
    DropdownMenuItem(
        selected = entry.targeted,
        onClick = onTarget,
        text = {
            AgentSummaryLabel(entry) {
                IconButton(
                    onClick = onClick,
                    modifier = Modifier.testTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.${entry.pubkeyHex}"),
                ) { AgentSummaryChevron(stringResource(R.string.agent_selector_description_unknown, entry.name)) }
            }
        },
        shapes = MenuDefaults.itemShape(position.first, position.second),
        leadingIcon = avatar,
        selectedLeadingIcon = avatar,
        supportingText = if (entry.targeted) ({ AgentTargetedLine() }) else null,
        colors = MenuDefaults.selectableItemColors(),
        modifier =
            rowTag.semantics {
                role = Role.Checkbox
                toggleableState = ToggleableState(entry.targeted)
                // TalkBack says what checking the row does: "double-tap to Mention in my messages".
                onClick(label = targetLabel) {
                    onTarget()
                    true
                }
            },
    )
}

/**
 * The agent's name and status·model beside [arrow]. The arrow sits in the text slot so long names and large fonts
 * shorten the label instead of squeezing the arrow.
 */
@Composable
private fun AgentSummaryLabel(
    entry: AgentSelectorEntry,
    arrow: @Composable () -> Unit,
) {
    val subtitle = agentSelectorSubtitle(entry, includeModel = true)
    val subtitleColor =
        if (entry.status == AgentStatus.WaitingForYou) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            subtitle?.let { line ->
                Text(
                    line,
                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                    color = subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        arrow()
    }
}

/** The chevron that marks a way into an agent's page. */
@Composable
private fun AgentSummaryChevron(description: String?) {
    Icon(
        painterResource(R.drawable.ic_chevron_right),
        description,
        Modifier.size(18.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The "@ Mention in my messages" line under the agent the viewer's messages mention. */
@Composable
private fun AgentTargetedLine() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(painterResource(R.drawable.ic_alternate_email), null, Modifier.size(14.dp))
        Text(
            stringResource(R.string.agent_selector_target),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One quick-setting or action row inside the composer agent popup. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorRow(
    @DrawableRes icon: Int,
    label: String,
    value: String?,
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
                        it,
                        style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Content),
                        color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = AgentValueMaxWidth),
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
            Column {
                EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                agentSelectorSubtitle(entry, includeModel = showModelInSubtitle)?.let { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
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

/**
 * Footer card opening the agents' overview sheet. One agent's page names it [moreSettings]: like the message menu's
 * More actions, it leads to that agent's other settings, which the overview shows with their values.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorDetailsGroup(
    groupIndex: Int,
    groupCount: Int,
    onDetails: () -> Unit,
    leadingSlotSize: Dp = AgentRowIconSize,
    moreSettings: Boolean = false,
) {
    val label = if (moreSettings) R.string.agent_selector_more_settings else R.string.agent_selector_details
    DropdownMenuGroup(
        shapes = MenuDefaults.groupShape(groupIndex, groupCount),
        border = amoledOutlineBorder(),
        shadowElevation = MenuDefaults.ShadowElevation,
    ) {
        AgentSelectorRow(
            icon = if (moreSettings) R.drawable.ic_tune else R.drawable.ic_info,
            label = stringResource(label),
            value = null,
            position = 0 to 1,
            enabled = true,
            onClick = onDetails,
            leadingSlotSize = leadingSlotSize,
        )
    }
}

/** Concise one-line subtitle combining optional install label, status (or Loading), and optional model name. */
@Composable
internal fun agentSelectorSubtitle(
    entry: AgentSelectorEntry,
    includeModel: Boolean,
    includeLabel: Boolean = true,
): String? {
    val labelText = entry.label?.takeIf { includeLabel && it.isNotBlank() }
    val statusText =
        (entry.status?.selectorLabel ?: R.string.agent_selector_loading.takeIf { entry.loading })
            ?.let { stringResource(it) }
    val modelText = entry.modelValue?.takeIf { includeModel && it.isNotBlank() }
    val parts = listOfNotNull(labelText, statusText, modelText)
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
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

internal const val AGENT_SELECTOR_AGENT_ROW_TAG_PREFIX = "composer.agent.menu.agent"
internal const val AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX = "composer.agent.menu.open"
internal val AgentHeaderAvatarSize = 32.dp
internal val AgentRowIconSize = 24.dp
private val AgentValueMaxWidth = 140.dp
