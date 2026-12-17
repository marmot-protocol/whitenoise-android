@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.outgoingPageGuard
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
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
    val retained = remember { arrayOf(shown) }
    val effectiveShown = if (popup.acceptsInput) shown else retained[0]
    SideEffect { if (popup.acceptsInput) retained[0] = shown }
    val currentShownKey by rememberUpdatedState(effectiveShown.key)
    val currentPopup by rememberUpdatedState(popup)
    val pageOrder = remember { IntArray(1) }
    AnimatedContent(
        targetState = effectiveShown,
        contentKey = { it.key },
        transitionSpec = {
            agentSelectorPageTransition(
                motion = motion,
                enteringForward = targetState.key.depth >= initialState.key.depth,
                targetZIndex = (++pageOrder[0]).toFloat(),
            )
        },
        label = "agent-selector-page",
    ) { target ->
        agentSelectorPageContent(
            entries = entries,
            target = target,
            isCurrentPage = target.key == effectiveShown.key,
            scrollModifier = scrollModifier,
            currentPopup = { currentPopup },
            isPageLive = { currentShownKey == target.key },
            onDismiss = onDismiss,
            onNavigate = onNavigate,
            resolveSetting = resolveSetting,
            onSet = onSet,
            onDetails = onDetails,
            onTarget = onTarget,
        )
    }
}

/** Renders one page inside [AgentSelectorPopupBody], guarding outgoing pages against late input and a11y focus. */
@Composable
@Suppress("LongParameterList")
private fun agentSelectorPageContent(
    entries: List<AgentSelectorEntry>,
    target: ResolvedAgentPage,
    isCurrentPage: Boolean,
    scrollModifier: Modifier,
    currentPopup: () -> PopupSurfaceMotion,
    isPageLive: () -> Boolean,
    onDismiss: () -> Unit,
    onNavigate: (AgentSelectorPage) -> Unit,
    resolveSetting: (AgentSelectorPage.Options) -> Pair<AgentSelectorEntry, AgentSessionSetting>?,
    onSet: (AgentSelectorEntry, AgentSessionSetting, String) -> Unit,
    onDetails: (String?) -> Unit,
    onTarget: ((AgentSelectorEntry) -> Unit)?,
) {
    val pageModifier = scrollModifier.outgoingPageGuard(isCurrentPage)
    val goFromPage: (AgentSelectorPage) -> Unit = { next ->
        if (currentPopup().acceptsInput && isPageLive()) onNavigate(next)
    }
    val openOptionsFromPage: (AgentSelectorEntry, AgentSessionSetting) -> Unit = { entry, setting ->
        goFromPage(AgentSelectorPage.Options(entry.pubkeyHex, entry.session, setting.id))
    }
    val closeDetailsFromPage: (String?) -> Unit = { agent ->
        if (isPageLive()) currentPopup().closeIfAccepting(onDismiss) { onDetails(agent) }
    }
    when (target) {
        ResolvedAgentPage.Root ->
            AgentSelectorMenuContent(
                entries = entries,
                onSetting = openOptionsFromPage,
                onOpenAgent = { entry -> goFromPage(AgentSelectorPage.Agent(entry.pubkeyHex)) },
                onDetails = { closeDetailsFromPage(entries.singleOrNull()?.pubkeyHex) },
                modifier = pageModifier,
                onTarget = currentPopup().closingTarget(onDismiss, onTarget, isPageLive),
                onPickTarget =
                    onTarget?.let { target ->
                        { entry -> if (currentPopup().acceptsInput && isPageLive()) target(entry) }
                    },
            )
        is ResolvedAgentPage.Agent ->
            AgentSelectorAgentPageContent(
                entry = target.entry,
                onBack = { goFromPage(AgentSelectorPage.Root) },
                onSetting = { setting -> openOptionsFromPage(target.entry, setting) },
                onDetails = { closeDetailsFromPage(target.entry.pubkeyHex) },
                modifier = pageModifier,
                onTarget =
                    currentPopup().closingTarget(onDismiss, onTarget, isPageLive)?.let { run ->
                        { run(target.entry) }
                    },
            )
        is ResolvedAgentPage.Options -> {
            val parent = parentPageFor(entries, target.entry.pubkeyHex)
            AgentSelectorOptionsContent(
                agentName = target.entry.name,
                setting = target.setting,
                onBack = { goFromPage(parent) },
                onChoose = { value ->
                    val livePopup = currentPopup()
                    if (livePopup.acceptsInput && isPageLive()) {
                        val latest = resolveSetting(target.key)
                        chooseAgentOption(livePopup, value, latest, parent, onNavigate, onDismiss, onSet)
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

private fun AnimatedContentTransitionScope<*>.agentSelectorPageTransition(
    motion: Boolean,
    enteringForward: Boolean,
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
        val sign = if (enteringForward) 1 else -1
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
 * and Reasoning effort, and More settings for the rest; for several agents, a compact one-row-per-agent list, then
 * Agent details for the general overview. With [onPickTarget], tapping a row picks or clears the agent the viewer's
 * messages mention and keeps the menu open, and each row's arrow drills into that agent; otherwise tapping a row
 * drills in.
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
            .widthIn(min = AgentMenuMinWidth, max = AgentMenuMaxWidth)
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
                    AgentSelectorSummaryRow(
                        entry = entry,
                        position = index to entries.size,
                        onClick = { onOpenAgent(entry) },
                        onTarget = onPickTarget?.let { pick -> { pick(entry) } },
                    )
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

/** Drill-in page for one agent inside a multi-agent popup, with Back returning to the agent list. */
@Composable
@Suppress("LongParameterList")
internal fun AgentSelectorAgentPageContent(
    entry: AgentSelectorEntry,
    onBack: () -> Unit,
    onSetting: (AgentSessionSetting) -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
    onTarget: (() -> Unit)? = null,
) {
    AgentSelectorSingleAgentBody(
        entry = entry,
        onBack = onBack,
        onSetting = onSetting,
        onDetails = onDetails,
        onTarget = onTarget,
        modifier = modifier,
    )
}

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
    val hasModelRow = quick.any { it.setting.id == AGENT_MODEL_SETTING_ID }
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
                    value = setting.setting.value,
                    position = (backCount + targetCount + row) to totalRows,
                    enabled = setting.enabled,
                    onClick = { onSetting(setting.setting) },
                )
            }
        }
        AgentSelectorDetailsGroup(1, 2, onDetails, moreSettings = true)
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

internal const val AGENT_SELECTOR_MENU_TAG = "composer.agent.menu"
internal const val AGENT_SELECTOR_OPTIONS_TAG = "composer.agent.options"
internal const val AGENT_SELECTOR_TARGET_ROW_TAG = "composer.agent.menu.target"
private val AgentMenuMinWidth = 248.dp
private val AgentMenuMaxWidth = 320.dp
private const val AGENT_PAGE_SLIDE_DIVISOR = 4
