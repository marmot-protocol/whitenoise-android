package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.AppRevision
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.AdaptiveContent
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.LocalWhiteNoiseTextFieldContainerColor
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.motionBoundsOnScreen
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.common.rememberSurfaceContainerLowBackdrop
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationFooter
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseElevation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** True inside a [SettingsList], where the list owns the spacing between headings, groups and helpers. */
internal val LocalSettingsList = staticCompositionLocalOf { false }

/** Identifies the actual scroll viewport; it is not a container visible-bounds intersection. */
internal val LocalSettingsNativeViewport = staticCompositionLocalOf<Any?> { null }

/** Settings destination frame: low-container canvas, matching top bar, fields on the lowest surface. */
@Composable
internal fun SettingsScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    contentWindowInsets: WindowInsets = WindowInsets.safeDrawing,
    prominentTitle: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    topBarContainerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    topBarScrolledContainerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    topBarActions: @Composable RowScope.() -> Unit = {},
    titleContent: (@Composable () -> Unit)? = null,
    topBarModifier: Modifier = Modifier,
    navigation: WhiteNoiseTopBarNavigation = WhiteNoiseTopBarNavigation.Back,
    bottomBar: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    WhiteNoiseScaffold(
        modifier = modifier.fillMaxSize(),
        contentWindowInsets = contentWindowInsets,
        topBar = {
            WhiteNoiseTopBar(
                title = title,
                modifier = topBarModifier,
                titleContent = titleContent,
                navigation = navigation,
                onBack = onBack,
                titleStyle =
                    if (prominentTitle) {
                        MaterialTheme.typography.headlineMedium
                    } else {
                        MaterialTheme.typography.titleLarge
                    },
                containerColor = topBarContainerColor,
                scrolledContainerColor = topBarScrolledContainerColor,
                actions = topBarActions,
            )
        },
        bottomBar = bottomBar,
        containerColor = containerColor,
    ) { padding ->
        CompositionLocalProvider(
            LocalWhiteNoiseTextFieldContainerColor provides MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            AdaptiveContent(modifier = Modifier.fillMaxSize().padding(padding)) { content() }
        }
    }
}

/**
 * Lazy settings column with 8 dp top and peer spacing, 24 dp bottom clearance, 8 dp between roots in one item.
 * Set [revealReady] to `false` while initial content above a search target is still loading so the one-shot
 * settings search reveal waits until the loaded layout is in place.
 */
@Suppress("LongMethod")
@Composable
internal fun SettingsList(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(top = WhiteNoiseSpacing.Related, bottom = WhiteNoiseSpacing.Section),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    listTag: String = "settings.list",
    itemModifier: @Composable LazyItemScope.(Any?) -> Modifier = { Modifier },
    backdrop: (() -> Color)? = rememberSurfaceContainerLowBackdrop(),
    revealReady: Boolean = true,
    content: LazyListScope.() -> Unit,
) {
    val firstRun = LocalFirstRunSettings.current
    val searchTarget = LocalSettingsSearchTarget.current.takeIf { revealReady }
    val itemIndices = remember(revealReady) { MutableStateFlow<Map<Any, Int>?>(null) }
    val revealConsumed = LocalSettingsSearchRevealConsumed.current
    LaunchedEffect(searchTarget?.id, revealConsumed, revealReady) {
        if (revealReady && !revealConsumed) {
            searchTarget?.itemKey?.let { key ->
                val indices = itemIndices.first { it != null }.orEmpty()
                indices[key]?.let { state.scrollToItem(it) }
            }
        }
    }
    val page = LocalSettingsCardMorph.current?.page
    val viewport = remember(page) { Any() }
    val view = LocalView.current
    DisposableEffect(page, viewport) { onDispose { page?.removeViewport(viewport) } }
    CompositionLocalProvider(
        LocalSettingsList provides true,
        LocalSettingsNativeViewport provides viewport,
        LocalSettingsSearchTarget provides searchTarget,
    ) {
        WhiteNoiseLazyColumn(
            modifier =
                modifier.fillMaxSize().testTag(listTag).onGloballyPositioned {
                    page?.reportViewport(viewport, it.motionBoundsOnScreen(view))
                },
            state = state,
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement,
            backdrop = backdrop,
            content = { itemIndices.value = emitSettingsListItems(firstRun, itemModifier, content) },
        )
    }
}

/** Emits filtered settings list items into [LazyListScope] and returns their key-to-index map. */
private fun LazyListScope.emitSettingsListItems(
    firstRun: FirstRunSettingsAccess?,
    itemModifier: @Composable LazyItemScope.(Any?) -> Modifier,
    content: LazyListScope.() -> Unit,
): Map<Any, Int> {
    val indices = mutableMapOf<Any, Int>()
    var itemIndex = 0
    val list = this
    val scope =
        object : LazyListScope by list {
            /** Adds one lazy item to the settings list. */
            override fun item(
                key: Any?,
                contentType: Any?,
                content: @Composable LazyItemScope.() -> Unit,
            ) {
                if (firstRun?.allowsItem(key) == false) return
                if (key != null) indices[key] = itemIndex
                itemIndex++
                list.item(key, contentType) {
                    CompositionLocalProvider(LocalSettingsSearchItemKey provides key) {
                        Column(modifier = itemModifier(key)) {
                            SettingsSearchRowReveal(null) {
                                Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                                    content()
                                }
                            }
                        }
                    }
                }
            }
        }
    scope.content()
    return indices
}

/**
 * Section label above a settings group at the 32 dp heading line, announced as a heading. [trailing] ends on the
 * same line at the matching end inset. A caller with its own controls beside the label may give up that [endInset].
 */
@Composable
internal fun SettingsSection(
    title: String,
    explanation: String? = null,
    endInset: Dp = WhiteNoiseSpacing.SettingsSectionInset,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    SectionHeader(
        text = title,
        trailing = trailing,
        modifier = Modifier.explainOnLongPress(explanation?.let { Explanation(title, it) }),
        contentPadding =
            PaddingValues(
                start = WhiteNoiseSpacing.SettingsSectionInset,
                top = if (LocalSettingsList.current) WhiteNoiseSpacing.FormField else WhiteNoiseSpacing.Section,
                end = endInset,
                bottom = if (LocalSettingsList.current) 0.dp else WhiteNoiseSpacing.Related,
            ),
    )
}

/**
 * Helper copy beneath a group at the same 32 dp content line, in the quiet supporting style. [modifier] wraps the
 * text, so semantics meant for the copy itself must merge descendants to reach it.
 */
@Composable
internal fun SettingsExplainer(
    text: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(
                    start = WhiteNoiseSpacing.SettingsSectionInset,
                    top = if (LocalSettingsList.current) 0.dp else WhiteNoiseSpacing.Related,
                    end = WhiteNoiseSpacing.SettingsSectionInset,
                ),
    ) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

/** Centered version line that closes the Settings home; the version name is the only build detail shown here. */
@Composable
internal fun SettingsVersionFooter(versionName: String) {
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.copy)
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = copyLabel) {
                    clipboard.copy(
                        buildIdentity(
                            versionName,
                            BuildConfig.VERSION_CODE,
                            AppRevision.FULL_SHA,
                            AppRevision.SOURCE_PR,
                        ),
                    )
                }.padding(WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("settings.version_footer"),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_content_copy),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.settings_version_label, versionName),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** A callout at the screen margin inside a settings list; error callouts use the error container. */
@Composable
internal fun SettingsCallout(
    text: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    isError: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    @DrawableRes icon: Int = if (isError) R.drawable.ic_error else R.drawable.ic_info,
) {
    WhiteNoiseCallout(
        modifier = modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        text = text,
        title = title,
        icon = icon,
        isError = isError,
        leading = leading,
    )
}

/**
 * Pinned action area above the navigation bar and keyboard, where a Save button lives. It takes the docked
 * tint unless [elevated] is false, for a page whose own colour already sets the area apart.
 */
@Composable
internal fun SettingsBottomAction(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.surface,
    elevated: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tonalElevation = if (elevated) WhiteNoiseElevation.Docked else WhiteNoiseElevation.None
    Surface(modifier = modifier, color = color, tonalElevation = tonalElevation) {
        Box(Modifier.fillMaxWidth().floatingDictationFooter()) {
            AdaptiveContent {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(WhiteNoiseSpacing.PinnedActionInset),
                    content = content,
                )
            }
        }
    }
}

/** Free-form content that occupies one group position: the group's shape and fill, no list-item semantics. */
@Suppress("FunctionNaming")
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingsGroupPanel(
    context: SettingsRowContext,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = context.containerColor,
        shape = context.shapes.shape,
        modifier = modifier.fillMaxWidth().settingsRowBorder(context),
    ) {
        // The scaffold's field fill is the panel surface. Restore the shared field's own fill here.
        CompositionLocalProvider(LocalWhiteNoiseTextFieldContainerColor provides Color.Unspecified) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

/** Free-form content on the group surface at the screen margin, for panels that are not a row list. */
@Composable
internal fun SettingsPanel(
    modifier: Modifier = Modifier,
    destination: Any? = null,
    surface: Any = destination ?: Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val border = amoledOutlineBorder()
    val native =
        rememberSettingsNativeSurface(
            destination = destination,
            surface = surface,
            shape = MaterialTheme.shapes.large,
            strokeColor = if (border == null) Color.Unspecified else Color.White,
        )
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .then(native.first)
                .settingsCardMorph(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = border,
    ) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

/**
 * A read-only row: its glyph, then the title over its value in the quiet supporting style, on the
 * group's shape and fill. The glyph shares the switch, link and action rows' column so mixed groups
 * stay aligned, and the row reads as one node for TalkBack and the icon audit. Holding a row with
 * [explanation] explains [title]. Optional [supporting] text sits under the value in the same style. A null [value]
 * leaves a one-line status row.
 */
@Composable
internal fun SettingsValue(
    context: SettingsRowContext,
    title: String,
    value: String?,
    modifier: Modifier = Modifier,
    explanation: String? = null,
    supporting: String? = null,
    leading: (@Composable () -> Unit)?,
) {
    SettingsGroupPanel(
        context,
        modifier
            .explainOnLongPress(explanation?.let { Explanation(title, it) })
            .semantics(mergeDescendants = true) { settingsRow = Unit },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.FormField),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            settingsLeadingSlot(leading, editable = true)?.let { slot ->
                Box(Modifier.padding(end = SettingsRowDefaults.LeadingContentGap)) { slot() }
            }
            Column(
                Modifier.weight(1f).padding(vertical = WhiteNoiseSpacing.Related + 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                value?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                supporting?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
