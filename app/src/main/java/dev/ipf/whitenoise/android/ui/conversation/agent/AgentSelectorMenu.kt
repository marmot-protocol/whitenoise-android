@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.outgoingPageGuard
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentMenuPositionProvider
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * The setting whose options the menu shows in place of the agents, by key: the page reads the setting from the current
 * entries, so it never offers or sends a value from a session that has since changed.
 */
private data class AgentSelectorChoice(
    val agent: String,
    val session: String?,
    val setting: String,
)

/**
 * The menu above the agent button, placed like the Plus menu and closed by an outside tap or Back. It lists each agent
 * in its own group, or one setting's options after a setting row is chosen.
 */
@Composable
internal fun AgentSelectorPopup(
    entries: List<AgentSelectorEntry>,
    expanded: Boolean,
    anchor: () -> IntRect,
    onDismiss: () -> Unit,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: () -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)? = null,
) {
    val density = LocalDensity.current
    val position =
        remember(anchor, density) {
            ComposerAttachmentMenuPositionProvider(
                currentSourceBounds = anchor,
                gapPx = with(density) { 10.dp.roundToPx() },
                edgePx = with(density) { 8.dp.roundToPx() },
            )
        }
    var choice by remember { mutableStateOf<AgentSelectorChoice?>(null) }
    var wasExpanded by remember { mutableStateOf(expanded) }
    if (expanded && !wasExpanded) {
        choice = null
    }
    wasExpanded = expanded
    val current by rememberUpdatedState(entries)

    fun AgentSelectorChoice.resolve() = current.resolveSetting(agent, session, setting)
    // An options page whose session changed or whose setting may no longer change goes back to the agents.
    val picked = choice?.let { it to it.resolve() }
    if (expanded && picked != null && picked.second == null) SideEffect { choice = null }
    KeyboardSafePopup(expanded, onDismiss, position, bottomAnchored = position.placedAbove) {
        val popup = this
        BoxWithConstraints {
            val menuMaxHeight = with(density) { position.maxHeight(maxHeight.roundToPx(), 48.dp.roundToPx()).toDp() }
            val scrollModifier = Modifier.heightIn(max = menuMaxHeight)
            val shown = picked?.let { (key, resolved) -> resolved?.let { key to it } }
            AgentSelectorPopupBody(
                entries = entries,
                shown = shown,
                popup = popup,
                scrollModifier = scrollModifier,
                onDismiss = onDismiss,
                onSelectChoice = { choice = it },
                resolveChoice = { it.resolve() },
                onSet = onSet,
                onDetails = onDetails,
                onTarget = onTarget,
            )
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun AgentSelectorPopupBody(
    entries: List<AgentSelectorEntry>,
    shown: Pair<AgentSelectorChoice, Pair<AgentSelectorEntry, AgentSessionSetting>>?,
    popup: PopupSurfaceMotion,
    scrollModifier: Modifier,
    onDismiss: () -> Unit,
    onSelectChoice: (AgentSelectorChoice?) -> Unit,
    resolveChoice: (AgentSelectorChoice) -> Pair<AgentSelectorEntry, AgentSessionSetting>?,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: () -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
) {
    val motion = rememberSystemAnimationsEnabled()
    val retained = remember { arrayOf(shown) }
    val effectiveShown = if (popup.acceptsInput) shown else retained[0]
    SideEffect { if (popup.acceptsInput) retained[0] = shown }
    val currentShown by rememberUpdatedState(effectiveShown)
    val currentPopup by rememberUpdatedState(popup)
    val pageOrder = remember { IntArray(1) }
    AnimatedContent(
        targetState = effectiveShown,
        contentKey = { it?.first },
        transitionSpec = {
            agentSelectorPageTransition(motion, targetState != null, (++pageOrder[0]).toFloat())
        },
        label = "agent-selector-page",
    ) { target ->
        val isCurrentPage = target?.first == effectiveShown?.first
        val pageModifier = scrollModifier.outgoingPageGuard(isCurrentPage)
        if (target == null) {
            AgentSelectorMenuContent(
                entries = entries,
                onSetting = { entry, setting ->
                    if (currentPopup.acceptsInput && currentShown == null) {
                        onSelectChoice(AgentSelectorChoice(entry.pubkeyHex, entry.session, setting.id))
                    }
                },
                onDetails = { if (currentShown == null) currentPopup.closeIfAccepting(onDismiss, onDetails) },
                modifier = pageModifier,
                onTarget = currentPopup.closingTarget(onDismiss, onTarget) { currentShown == null },
            )
        } else {
            val (key, resolved) = target
            AgentSelectorOptionsContent(
                agentName = resolved.first.name,
                setting = resolved.second,
                onBack = { if (currentPopup.acceptsInput && currentShown?.first == key) onSelectChoice(null) },
                onChoose = { value ->
                    if (!currentPopup.acceptsInput || currentShown?.first != key) return@AgentSelectorOptionsContent
                    val latest = resolveChoice(key)?.takeIf { (_, setting) -> value in setting.options }
                    if (latest == null) {
                        onSelectChoice(null)
                    } else {
                        currentPopup.closeIfAccepting(onDismiss) {
                            if (value != latest.second.value) onSet(latest.first, latest.second, value)
                        }
                    }
                },
                modifier = pageModifier,
            )
        }
    }
}

private fun AnimatedContentTransitionScope<*>.agentSelectorPageTransition(
    motion: Boolean,
    enteringOptions: Boolean,
    targetZIndex: Float,
): ContentTransform =
    if (!motion) {
        ContentTransform(
            EnterTransition.None,
            ExitTransition.None,
            targetContentZIndex = targetZIndex,
            sizeTransform = SizeTransform(clip = true) { _, _ -> snap() },
        )
    } else {
        val sign = if (enteringOptions) 1 else -1
        val enter =
            slideInHorizontally(SurfaceMotion.Open.spec()) { width -> sign * width / AGENT_PAGE_SLIDE_DIVISOR } +
                fadeIn(SurfaceMotion.Open.spec())
        val exit =
            slideOutHorizontally(SurfaceMotion.Close.spec()) { width -> -sign * width / AGENT_PAGE_SLIDE_DIVISOR } +
                fadeOut(SurfaceMotion.Close.spec())
        ContentTransform(
            enter,
            exit,
            targetContentZIndex = targetZIndex,
            sizeTransform = SizeTransform(clip = true) { _, _ -> SurfaceMotion.Open.spec() },
        )
    }

private fun PopupSurfaceMotion.closeIfAccepting(
    onDismiss: () -> Unit,
    action: () -> Unit,
) {
    if (!acceptsInput) return
    // The menu stays composed through its exit, so the action starts on the tap.
    closeNow {
        onDismiss()
        action()
    }
}

/** [onTarget] for a chosen agent, run as the menu closes; null when the menu offers no target. */
private fun PopupSurfaceMotion.closingTarget(
    onDismiss: () -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
    isCurrentPage: () -> Boolean,
): ((AgentSelectorEntry) -> Unit)? {
    val target = onTarget ?: return null
    return { entry -> if (isCurrentPage()) closeIfAccepting(onDismiss) { target(entry) } }
}

/**
 * Every agent's group, with who it is, how it is doing, whether the viewer's messages go to it and its session
 * settings, then a final group linking to the chat's agent details, which cover every agent. The message row shows only
 * with [onTarget].
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorMenuContent(
    entries: List<AgentSelectorEntry>,
    onSetting: (AgentSelectorEntry, AgentSessionSetting) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
    onTarget: ((AgentSelectorEntry) -> Unit)? = null,
) {
    Column(
        modifier
            .boundedIntrinsicWidth(IntrinsicSize.Max)
            .widthIn(min = AgentMenuMinWidth, max = AgentMenuMaxWidth)
            .fadingVerticalScroll(rememberScrollState())
            .testTag(AGENT_SELECTOR_MENU_TAG),
        verticalArrangement = Arrangement.spacedBy(MenuDefaults.GroupSpacing),
    ) {
        val groups = entries.size + 1
        entries.forEachIndexed { index, entry ->
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(index, groups),
                border = amoledOutlineBorder(),
                shadowElevation = MenuDefaults.ShadowElevation,
            ) {
                AgentSelectorHeader(entry)
                val first = if (onTarget != null) 1 else 0
                val rows = entry.settings.size + first
                if (onTarget != null) AgentSelectorTargetRow(entry.targeted, rows) { onTarget(entry) }
                entry.settings.forEachIndexed { row, setting ->
                    AgentSelectorRow(
                        icon = setting.setting.icon,
                        label = setting.setting.label,
                        value = setting.setting.value,
                        position = row + first to rows,
                        enabled = setting.enabled,
                        onClick = if (setting.opensOptions) ({ onSetting(entry, setting.setting) }) else null,
                    )
                }
            }
        }
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(entries.size, groups),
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
            )
        }
    }
}

/** The agent's avatar, name and status at the top of its group; a loading line until its session is read. */
@Composable
private fun AgentSelectorHeader(entry: AgentSelectorEntry) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AgentLabAvatar(entry, AgentHeaderAvatarSize)
        Column {
            EmojiLabel(entry.name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
            entry.label?.let { label ->
                EmojiLabel(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val line =
                entry.status?.selectorLabel ?: R.string.agent_selector_loading.takeIf { entry.loading }
            line?.let {
                Text(
                    stringResource(it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (entry.promptHolders.isNotEmpty()) {
                Text(
                    pluralStringResource(
                        R.plurals.agent_prompt_restricted,
                        entry.promptHolders.size,
                        listNames(entry.promptHolders),
                        entry.name,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * One menu row: icon, label, and the current value with a chevron when the row opens something. A row without
 * [onClick] only shows its value in the ordinary colours; a disabled row keeps Material's disabled colours.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList") // One row's presentation and its single action.
private fun AgentSelectorRow(
    @DrawableRes icon: Int,
    label: String,
    value: String?,
    position: Pair<Int, Int>,
    enabled: Boolean,
    onClick: (() -> Unit)?,
) {
    val colors = MenuDefaults.selectableItemColors()
    val valueOnly = enabled && onClick == null
    DropdownMenuItem(
        text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = { onClick?.invoke() },
        leadingIcon = { Icon(painterResource(icon), null, Modifier.size(24.dp)) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                value?.let {
                    Text(
                        it,
                        // Values such as paths and model names read in their own direction in a right-to-left menu.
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

/**
 * The agent's first row: picks it to receive the viewer's messages, each sent with its mention first, or clears that
 * choice when it is picked. A check replaces the @ while it is picked.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AgentSelectorTargetRow(
    targeted: Boolean,
    rows: Int,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        selected = targeted,
        onClick = onClick,
        text = { Text(stringResource(R.string.agent_selector_target), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shapes = MenuDefaults.itemShape(0, rows),
        // An on/off setting, read as a checked or unchecked checkbox rather than a selected option.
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

/**
 * One setting's options; the current one is selected and choosing it changes nothing. The first row goes back and
 * names the agent with the setting, so the options read as that agent's in a chat with several.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AgentSelectorOptionsContent(
    agentName: String,
    setting: AgentSessionSetting,
    onBack: () -> Unit,
    onChoose: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = setting.options.size + 1
    DropdownMenuGroup(
        shapes = MenuDefaults.groupShapes(),
        border = amoledOutlineBorder(),
        shadowElevation = MenuDefaults.ShadowElevation,
        modifier =
            modifier
                .boundedIntrinsicWidth(IntrinsicSize.Max)
                .widthIn(min = AgentMenuMinWidth, max = AgentMenuMaxWidth)
                .testTag(AGENT_SELECTOR_OPTIONS_TAG),
    ) {
        Column(Modifier.fadingVerticalScroll(rememberScrollState())) {
            DropdownMenuItem(
                text = {
                    Text(
                        "$agentName · ${setting.label}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                onClick = onBack,
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back), Modifier.size(24.dp))
                },
                shape = MenuDefaults.itemShape(0, count).shape,
                colors = MenuDefaults.selectableItemColors(),
            )
            setting.options.forEachIndexed { index, option ->
                DropdownMenuItem(
                    selected = option == setting.value,
                    onClick = { onChoose(option) },
                    text = {
                        Text(
                            option,
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    shapes = MenuDefaults.itemShape(index + 1, count),
                    selectedLeadingIcon = { Icon(painterResource(R.drawable.ic_check), null, Modifier.size(24.dp)) },
                    colors = MenuDefaults.selectableItemColors(),
                )
            }
        }
    }
}

private val AgentSessionSetting.icon: Int
    get() = if (id == AGENT_MODEL_SETTING_ID) R.drawable.ic_memory else R.drawable.ic_tune

internal const val AGENT_SELECTOR_MENU_TAG = "composer.agent.menu"
internal const val AGENT_SELECTOR_OPTIONS_TAG = "composer.agent.options"
internal const val AGENT_SELECTOR_TARGET_ROW_TAG = "composer.agent.menu.target"
private val AgentMenuMinWidth = 248.dp
private val AgentMenuMaxWidth = 320.dp
private val AgentValueMaxWidth = 140.dp
private val AgentHeaderAvatarSize = 32.dp
private const val AGENT_PAGE_SLIDE_DIVISOR = 4
