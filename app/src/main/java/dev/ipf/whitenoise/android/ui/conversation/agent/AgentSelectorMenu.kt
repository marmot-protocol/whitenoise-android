@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.pageInputGuard
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.surfacePageAcceptsInput
import dev.ipf.whitenoise.android.ui.common.surfacePageTransition
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentMenuPositionProvider
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * The popup above the composer's agent button, placed like the Plus menu and closed by an outside tap or Back. A
 * single agent opens directly on its quick controls; several agents open on a compact one-row-per-agent list that
 * drills smoothly into any agent's quick controls and setting options.
 */
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorPopup(
    entries: List<AgentSelectorEntry>,
    expanded: Boolean,
    anchor: () -> IntRect,
    onDismiss: () -> Unit,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: (String?) -> Unit,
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
    var page by remember { mutableStateOf<AgentSelectorPage>(AgentSelectorPage.Root) }
    var wasExpanded by remember { mutableStateOf(expanded) }
    if (expanded && !wasExpanded) {
        page = AgentSelectorPage.Root
    }
    wasExpanded = expanded
    val current by rememberUpdatedState(entries)
    val resolved = current.resolvePage(page)
    if (expanded && resolved == null) {
        val fallback = current.fallbackPage(page)
        SideEffect { page = fallback }
    }
    KeyboardSafePopup(expanded, onDismiss, position, bottomAnchored = position.placedAbove) {
        val popup = this
        BoxWithConstraints(Modifier.exposePerformanceTestTags()) {
            val menuMaxHeight = with(density) { position.maxHeight(maxHeight.roundToPx(), 48.dp.roundToPx()).toDp() }
            val scrollModifier = Modifier.heightIn(max = menuMaxHeight)
            AgentSelectorPopupBody(
                entries = entries,
                shown = resolved ?: ResolvedAgentPage.Root,
                popup = popup,
                scrollModifier = scrollModifier,
                onDismiss = onDismiss,
                onNavigate = { page = it },
                resolveSetting = { opt -> current.resolveSetting(opt.agent, opt.session, opt.setting) },
                onSet = onSet,
                onDetails = onDetails,
                onTarget = onTarget,
            )
        }
    }
}

/** Keeps page navigation and button actions bound to the active popup. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList")
private fun AgentSelectorPopupBody(
    entries: List<AgentSelectorEntry>,
    shown: ResolvedAgentPage,
    popup: PopupSurfaceMotion,
    scrollModifier: Modifier,
    onDismiss: () -> Unit,
    onNavigate: (AgentSelectorPage) -> Unit,
    resolveSetting: (AgentSelectorPage.Options) -> Pair<AgentSelectorEntry, AgentSessionSetting>?,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: (String?) -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
) {
    val motion = rememberSystemAnimationsEnabled()
    val page = shown to entries
    val retained = remember { arrayOf(page) }
    val (effectiveShown, visibleEntries) = if (popup.acceptsInput) page else retained[0]
    SideEffect { if (popup.acceptsInput) retained[0] = page }
    val currentShownKey by rememberUpdatedState(effectiveShown.key)
    val currentPopup by rememberUpdatedState(popup)
    val pageOrder = remember { IntArray(1) }
    val pages = updateTransition(targetState = effectiveShown, label = "agent-selector-page")
    // Each page owns its menu groups. Keep a single opaque surface beneath their staggered fades,
    // then restore the gaps between groups when the new page settles.
    val backdrop =
        if (motion && (pages.currentState.key != pages.targetState.key || pages.isRunning)) {
            val shape = MenuDefaults.groupShapes().shape
            val fill = Modifier.clip(shape).background(MenuDefaults.groupStandardContainerColor)
            amoledOutlineBorder()?.let { fill.border(it, shape) } ?: fill
        } else {
            Modifier
        }
    pages.AnimatedContent(
        modifier = backdrop,
        contentKey = { it.key },
        transitionSpec = {
            surfacePageTransition(
                motion = motion,
                forward = targetState.key.depth >= initialState.key.depth,
                targetZIndex = (++pageOrder[0]).toFloat(),
            )
        },
    ) { target ->
        val active by rememberUpdatedState(surfacePageAcceptsInput(motion, target.key == effectiveShown.key))
        Box(Modifier.pageInputGuard(active), propagateMinConstraints = true) {
            agentSelectorPageContent(
                entries = visibleEntries,
                target = target,
                pageModifier = scrollModifier,
                currentPopup = { currentPopup },
                isPageLive = { active && currentShownKey == target.key },
                onDismiss = onDismiss,
                onNavigate = onNavigate,
                resolveSetting = resolveSetting,
                onSet = onSet,
                onDetails = onDetails,
                onTarget = onTarget,
            )
        }
    }
}

/** Renders one page inside [AgentSelectorPopupBody], checking its current eligibility again in callbacks. */
@Composable
@Suppress("LongParameterList")
private fun agentSelectorPageContent(
    entries: List<AgentSelectorEntry>,
    target: ResolvedAgentPage,
    pageModifier: Modifier,
    currentPopup: () -> PopupSurfaceMotion,
    isPageLive: () -> Boolean,
    onDismiss: () -> Unit,
    onNavigate: (AgentSelectorPage) -> Unit,
    resolveSetting: (AgentSelectorPage.Options) -> Pair<AgentSelectorEntry, AgentSessionSetting>?,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: (String?) -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
) {
    val accepts = { currentPopup().acceptsInput && isPageLive() }
    val goFromPage: (AgentSelectorPage) -> Unit = { next -> if (accepts()) onNavigate(next) }
    val openOptionsFromPage: (AgentSelectorEntry, AgentSessionSetting) -> Unit = { entry, setting ->
        goFromPage(AgentSelectorPage.Options(entry.pubkeyHex, entry.session, setting.id))
    }
    val closeDetailsFromPage: (String?) -> Unit = { agent ->
        if (isPageLive()) currentPopup().closeIfAccepting(onDismiss) { onDetails(agent) }
    }
    when (target) {
        ResolvedAgentPage.Root ->
            AgentSelectorMenuContent(
                entries = entries.map { it.stoppingWhile(accepts) },
                onSetting = openOptionsFromPage,
                onOpenAgent = { entry -> goFromPage(AgentSelectorPage.Agent(entry.pubkeyHex)) },
                onDetails = { closeDetailsFromPage(entries.singleOrNull()?.pubkeyHex) },
                modifier = pageModifier,
                onTarget = currentPopup().closingTarget(onDismiss, onTarget, isPageLive),
                onPickTarget =
                    onTarget?.let { target ->
                        { entry -> if (accepts()) target(entry) }
                    },
            )
        is ResolvedAgentPage.Agent ->
            AgentSelectorAgentPageContent(
                entry = target.entry.stoppingWhile(accepts),
                onBack = { goFromPage(AgentSelectorPage.Root) },
                onSetting = { setting -> openOptionsFromPage(target.entry, setting) },
                onDetails = { closeDetailsFromPage(target.entry.pubkeyHex) },
                modifier = pageModifier,
            )
        is ResolvedAgentPage.Options -> {
            val parent = parentPageFor(entries, target.entry.pubkeyHex)
            AgentSelectorOptionsContent(
                agentName = target.entry.name,
                setting = target.setting,
                onBack = { goFromPage(parent) },
                onChoose = { value ->
                    if (accepts()) {
                        val latest = resolveSetting(target.key)
                        chooseAgentOption(currentPopup(), value, latest, parent, onNavigate, onDismiss, onSet)
                    }
                },
                modifier = pageModifier,
            )
        }
    }
}

@Suppress("LongParameterList")
private fun chooseAgentOption(
    popup: PopupSurfaceMotion,
    value: String,
    latest: Pair<AgentSelectorEntry, AgentSessionSetting>?,
    parentPage: AgentSelectorPage,
    onNavigate: (AgentSelectorPage) -> Unit,
    onDismiss: () -> Unit,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
) {
    val valid = latest?.takeIf { (_, setting) -> value in setting.options }
    if (valid == null) {
        onNavigate(parentPage)
    } else {
        popup.closeIfAccepting(onDismiss) {
            if (value != valid.second.value) onSet(valid.first, valid.second, value)
        }
    }
}

private fun PopupSurfaceMotion.closeIfAccepting(
    onDismiss: () -> Unit,
    action: () -> Unit,
) {
    if (!acceptsInput) return
    closeNow {
        onDismiss()
        action()
    }
}

private fun PopupSurfaceMotion.closingTarget(
    onDismiss: () -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
    isCurrentPage: () -> Boolean,
): ((AgentSelectorEntry) -> Unit)? {
    val target = onTarget ?: return null
    return { entry -> if (isCurrentPage()) closeIfAccepting(onDismiss) { target(entry) } }
}

/**
 * Root popup content: for a single agent, shows its compact header, optional group target toggle, a changeable Model
 * and Reasoning effort, and Agent details for the rest; for several agents, a compact one-row-per-agent list, then
 * Agent details for the general overview. A working agent has its own Stop beside its name. With [onPickTarget], each
 * row's mention toggle picks or clears the agent the viewer's messages mention and keeps the menu open. Tapping the
 * rest of the row opens the agent's settings.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorMenuContent(
    entries: List<AgentSelectorEntry>,
    onSetting: (AgentSelectorEntry, AgentSessionSetting) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
    onTarget: ((AgentSelectorEntry) -> Unit)? = null,
    onOpenAgent: (AgentSelectorEntry) -> Unit = {},
    onPickTarget: ((AgentSelectorEntry) -> Unit)? = null,
) {
    if (entries.size == 1) {
        val entry = entries.single()
        AgentSelectorSingleAgentBody(
            entry = entry,
            onBack = null,
            onSetting = { setting -> onSetting(entry, setting) },
            onDetails = onDetails,
            onTarget = onTarget?.let { target -> { target(entry) } },
            modifier = modifier,
        )
        return
    }
    Column(
        modifier
            .boundedIntrinsicWidth(IntrinsicSize.Max)
            .widthIn(min = agentListMinWidth(entries), max = AgentMenuMaxWidth)
            .fadingVerticalScroll(rememberScrollState())
            .testTag(AGENT_SELECTOR_MENU_TAG),
        verticalArrangement = Arrangement.spacedBy(MenuDefaults.GroupSpacing),
    ) {
        val groupCount = listOfNotNull(entries.firstOrNull()).size + 1
        if (entries.isNotEmpty()) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(groupCount - 2, groupCount),
                border = amoledOutlineBorder(),
                shadowElevation = MenuDefaults.ShadowElevation,
            ) {
                entries.forEachIndexed { index, entry ->
                    key(entry.pubkeyHex) {
                        AgentSelectorSummaryRow(
                            entry = entry,
                            position = index to entries.size,
                            onClick = { onOpenAgent(entry) },
                            onTarget = onPickTarget?.let { pick -> { pick(entry) } },
                        )
                    }
                }
            }
        }
        AgentSelectorDetailsGroup(
            groupIndex = groupCount - 1,
            groupCount = groupCount,
            onDetails = onDetails,
            leadingSlotSize = if (entries.isNotEmpty()) AgentHeaderAvatarSize else AgentRowIconSize,
        )
    }
}

/** Full width once a Stop has shown, so a turn that ends while the list is open moves no other button in it. */
@Composable
private fun agentListMinWidth(entries: List<AgentSelectorEntry>): Dp {
    val stopShown = remember { mutableStateOf(false) }
    val stops = entries.any { it.stop != null }
    SideEffect { if (stops) stopShown.value = true }
    return if (stops || stopShown.value) AgentMenuMaxWidth else AgentMenuMinWidth
}

/** Drill-in page for one agent inside a multi-agent popup, with Back returning to the agent list. */
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorAgentPageContent(
    entry: AgentSelectorEntry,
    onBack: () -> Unit,
    onSetting: (AgentSessionSetting) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AgentSelectorSingleAgentBody(
        entry = entry,
        onBack = onBack,
        onSetting = onSetting,
        onDetails = onDetails,
        onTarget = null,
        modifier = modifier,
    )
}

/** One agent's compact controls, shown directly when it is the only one or after its row is opened. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("LongParameterList")
private fun AgentSelectorSingleAgentBody(
    entry: AgentSelectorEntry,
    onBack: (() -> Unit)?,
    onSetting: (AgentSessionSetting) -> Unit,
    onDetails: () -> Unit,
    onTarget: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val quick = entry.quickSettings
    // A Model row without a value leaves the header to name the model, or to say there is none yet.
    val hasModelRow = quick.any { it.setting.id == AGENT_MODEL_SETTING_ID && !it.setting.value.isNullOrBlank() }
    Column(
        modifier
            .boundedIntrinsicWidth(IntrinsicSize.Max)
            .widthIn(min = AgentMenuMinWidth, max = AgentMenuMaxWidth)
            .fadingVerticalScroll(rememberScrollState())
            .testTag(AGENT_SELECTOR_MENU_TAG),
        verticalArrangement = Arrangement.spacedBy(MenuDefaults.GroupSpacing),
    ) {
        DropdownMenuGroup(
            shapes = MenuDefaults.groupShape(0, 2),
            border = amoledOutlineBorder(),
            shadowElevation = MenuDefaults.ShadowElevation,
        ) {
            val backCount = if (onBack != null) 1 else 0
            val targetCount = if (onTarget != null) 1 else 0
            val totalRows = backCount + targetCount + quick.size
            if (onBack != null) {
                AgentSelectorBackHeader(
                    entry = entry,
                    showModelInSubtitle = !hasModelRow,
                    totalRows = totalRows,
                    onBack = onBack,
                )
            } else {
                AgentSelectorHeader(entry, showModelInSubtitle = !hasModelRow)
            }
            if (onTarget != null) {
                AgentSelectorTargetRow(
                    targeted = entry.targeted,
                    position = backCount to totalRows,
                    onClick = onTarget,
                )
            }
            quick.forEachIndexed { row, setting ->
                AgentSelectorRow(
                    icon = setting.setting.icon,
                    label = setting.setting.label,
                    value = setting.setting.value?.let { setting.setting.optionText(it) },
                    position = (backCount + targetCount + row) to totalRows,
                    enabled = setting.enabled,
                    onClick = { onSetting(setting.setting) },
                )
            }
        }
        AgentSelectorDetailsGroup(1, 2, onDetails)
    }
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
    val notice = setting.choiceNotice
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
            if (notice != null) {
                Text(
                    text = stringResource(notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            setting.options.forEachIndexed { index, option ->
                DropdownMenuItem(
                    selected = option == setting.value,
                    onClick = { onChoose(option) },
                    text = {
                        val words = setting.optionText(option)
                        Text(
                            words.shown,
                            modifier = Modifier.speakingExactValue(words.shown, words.exact),
                            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                            maxLines = 2,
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

internal const val AGENT_SELECTOR_MENU_TAG = "composer.agent.menu"
internal const val AGENT_SELECTOR_OPTIONS_TAG = "composer.agent.options"
internal const val AGENT_SELECTOR_TARGET_ROW_TAG = "composer.agent.menu.target"
private val AgentMenuMinWidth = 248.dp
private val AgentMenuMaxWidth = 320.dp
