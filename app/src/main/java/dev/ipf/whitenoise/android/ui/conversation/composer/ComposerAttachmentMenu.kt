@file:Suppress("FunctionNaming", "MatchingDeclarationName", "TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toRect
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.PopupPositionProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.design.KeyboardSafePopup
import dev.ipf.whitenoise.android.ui.navigation.DictationLauncherOrigin
import dev.ipf.whitenoise.android.ui.navigation.LocalDictationLauncherOrigin
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * Above-Add placement mirrors the pinned prototype, with its below-anchor fallback in short windows. The popup
 * observes [currentSourceBounds] while it positions, so it follows the Add button without recomposing.
 */
internal class ComposerAttachmentMenuPositionProvider(
    private val currentSourceBounds: () -> IntRect,
    private val gapPx: Int,
    private val edgePx: Int,
) : PopupPositionProvider {
    private val sourceBounds get() = currentSourceBounds()
    var placedAbove by mutableStateOf(true)
        private set

    /** A raised Add button bounds the viewport even when the popup measures the full window. */
    fun maxHeight(
        windowHeightPx: Int,
        minimumViewportPx: Int,
    ): Int {
        val above = (minOf(sourceBounds.top, windowHeightPx) - gapPx - edgePx).coerceAtLeast(0)
        val below = (windowHeightPx - sourceBounds.bottom - gapPx - edgePx).coerceAtLeast(0)
        return if (above >= minimumViewportPx) above else maxOf(above, below)
    }

    /** Anchors the menu above the attachment button, clamped to the window. */
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val preferredX =
            if (layoutDirection == LayoutDirection.Ltr) {
                sourceBounds.left
            } else {
                sourceBounds.right - popupContentSize.width
            }
        val availableWidth = windowSize.width - edgePx * 2
        val x =
            if (popupContentSize.width >= availableWidth) {
                (windowSize.width - popupContentSize.width) / 2
            } else {
                preferredX.coerceIn(edgePx, windowSize.width - edgePx - popupContentSize.width)
            }
        val aboveY = sourceBounds.top - gapPx - popupContentSize.height
        val belowY = sourceBounds.bottom + gapPx
        val fitsBelow = belowY + popupContentSize.height <= windowSize.height - edgePx
        val above = aboveY >= edgePx || !fitsBelow
        placedAbove = above
        val preferredY = if (above) aboveY else belowY
        val lastY = (windowSize.height - edgePx - popupContentSize.height).coerceAtLeast(edgePx)
        val y = preferredY.coerceIn(edgePx, lastY)
        return IntOffset(x, y)
    }
}

/** Text actions the Plus menu offers whenever they are not pinned to the toolbar. */
internal val composerMenuTextShortcuts =
    setOf(
        ComposerShortcut.Commands,
        ComposerShortcut.Emoji,
        ComposerShortcut.Paste,
        ComposerShortcut.Dictation,
        ComposerShortcut.Translate,
    )

/** Callbacks for unpinned text actions; Paste reports false when the system denies clipboard access. */
internal data class ComposerMenuTextShortcuts(
    /** Agent slash commands; offered only in a chat where an agent lists some. */
    val onCommands: (() -> Unit)? = null,
    val onEmoji: (() -> Unit)? = null,
    val onPaste: (() -> Boolean)? = null,
    val onDictation: (() -> Unit)? = null,
    val onTranslate: (() -> Unit)? = null,
    val translateActive: Boolean = false,
    val pasteAccepted: () -> Boolean = { true },
) {
    /** Drops actions already pinned to the toolbar or unavailable in this composer. */
    fun onlyHidden(hidden: Set<ComposerShortcut>): ComposerMenuTextShortcuts =
        ComposerMenuTextShortcuts(
            onCommands = onCommands?.takeIf { ComposerShortcut.Commands in hidden },
            onEmoji = onEmoji?.takeIf { ComposerShortcut.Emoji in hidden },
            onPaste = onPaste?.takeIf { ComposerShortcut.Paste in hidden },
            onDictation = onDictation?.takeIf { ComposerShortcut.Dictation in hidden },
            onTranslate = onTranslate?.takeIf { ComposerShortcut.Translate in hidden },
            translateActive = translateActive,
            pasteAccepted = pasteAccepted,
        )
}

/** Native acquisition callbacks in the prototype command surface; no picker or permission owner is replaced. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
// Nullable platform acquisition callbacks form a declarative menu catalog, not alternative control-flow owners.
internal fun ComposerAttachmentMenu(
    anchorBounds: () -> IntRect,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onCamera: (() -> Unit)?,
    onGallery: (() -> Unit)?,
    onFiles: (() -> Unit)?,
    onLocation: (() -> Unit)?,
    onUser: (() -> Unit)?,
    onContact: (() -> Unit)?,
    onPoll: (() -> Unit)? = null,
    onSticker: (() -> Unit)? = null,
    onVoiceNote: (() -> Unit)? = null,
    onSearchGifs: (() -> Unit)? = null,
    onInsertDateTime: (() -> Unit)? = null,
    textShortcuts: ComposerMenuTextShortcuts = ComposerMenuTextShortcuts(),
    onCustomize: (() -> Unit)? = null,
    onRouteOrigin: (ComposerShortcut, Rect?) -> Unit = { _, _ -> },
    overlayBackRegistrar: ComposerOverlayBackRegistrar? = null,
) {
    val hostView = LocalView.current
    val textToolbar = LocalTextToolbar.current
    val density = LocalDensity.current
    val position = rememberAttachmentMenuPosition(anchorBounds, density)
    val queuedAction = remember(expanded) { QueuedComposerMenuAction() }
    val backRegistration = remember(overlayBackRegistrar) { overlayBackRegistrar?.let { it::register } }
    prewarmEmojiDataEffect()
    KeyboardSafePopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        popupPositionProvider = position,
        backRegistration = backRegistration,
        consumeBack = queuedAction::cancel,
    ) {
        val items =
            composerAttachmentMenuItems(
                hostView = hostView,
                textToolbar = textToolbar,
                anchorBounds = anchorBounds,
                onDismiss = onDismiss,
                onCamera = onCamera,
                onGallery = onGallery,
                onFiles = onFiles,
                onLocation = onLocation,
                onUser = onUser,
                onContact = onContact,
                onPoll = onPoll,
                onSticker = onSticker,
                onVoiceNote = onVoiceNote,
                onSearchGifs = onSearchGifs,
                onInsertDateTime = onInsertDateTime,
                textShortcuts = textShortcuts,
                onCustomize = onCustomize,
                onRouteOrigin = onRouteOrigin,
            )
        val popupMotion = this
        BoxWithConstraints {
            val menuMaxHeight =
                with(density) {
                    position.maxHeight(maxHeight.roundToPx(), 48.dp.roundToPx()).toDp()
                }
            // A popup hands its content the window's width, and the Expressive menu rows fill
            // whatever they are given, so without this the menu ran edge to edge. The prototype's
            // menu popup sizes to its widest label; wrapping to the intrinsic width matches it.
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShapes(),
                border = amoledOutlineBorder(),
                shadowElevation = MenuDefaults.ShadowElevation,
                modifier =
                    Modifier
                        .boundedIntrinsicWidth(IntrinsicSize.Max)
                        .heightIn(max = menuMaxHeight)
                        .attachmentMenuSemantics(),
            ) {
                Column(Modifier.fadingVerticalScroll(rememberScrollState())) {
                    items.forEachIndexed { index, item ->
                        ComposerAttachmentMenuRow(popupMotion, index, items.size, item, queuedAction, onDismiss)
                    }
                }
            }
        }
    }
}

/** Tags the menu and names it as a pane, so a screen reader announces "Add attachment" when it opens. */
@Composable
private fun Modifier.attachmentMenuSemantics(): Modifier {
    val title = stringResource(R.string.attach_options)
    return testTag("conversation.attachment.menu").semantics { paneTitle = title }
}

/** Remembers the menu position provider anchored to [anchorBounds] at [density]. */
@Composable
private fun rememberAttachmentMenuPosition(
    anchorBounds: () -> IntRect,
    density: androidx.compose.ui.unit.Density,
): ComposerAttachmentMenuPositionProvider =
    remember(anchorBounds, density) {
        ComposerAttachmentMenuPositionProvider(
            currentSourceBounds = anchorBounds,
            gapPx = with(density) { 10.dp.roundToPx() },
            edgePx = with(density) { 8.dp.roundToPx() },
        )
    }

/** Builds the text-shortcut items shown inside the composer attachment popup. */
@Composable
private fun composerMenuTextItems(
    hostView: View,
    textToolbar: TextToolbar,
    textShortcuts: ComposerMenuTextShortcuts,
    anchorBounds: () -> IntRect,
    explain: @Composable (ComposerShortcut) -> Modifier,
): List<WhiteNoiseMenuItem> {
    val dictationOrigin = rememberMenuDictationOrigin(hostView)
    return listOfNotNull(
        textShortcuts.onCommands?.let {
            composerMenuShortcutItem(ComposerShortcut.Commands, explain(ComposerShortcut.Commands), onClick = it)
        },
        textShortcuts.onEmoji?.let {
            composerMenuShortcutItem(ComposerShortcut.Emoji, explain(ComposerShortcut.Emoji), onClick = it)
        },
        textShortcuts.onPaste?.let { paste ->
            composerMenuShortcutItem(ComposerShortcut.Paste, explain(ComposerShortcut.Paste)) {
                // Denied clipboard reads fall back to the trusted system Paste menu at the Plus button.
                if (!paste()) {
                    textToolbar.showMenu(
                        rect = anchorBounds().toRect(),
                        onPasteRequested = { if (textShortcuts.pasteAccepted()) paste() },
                    )
                }
            }
        },
        textShortcuts.onDictation?.let { dictate ->
            composerMenuShortcutItem(
                ComposerShortcut.Dictation,
                dictationOrigin.modifier.then(explain(ComposerShortcut.Dictation)),
            ) {
                dictationOrigin.latch()
                dictate()
            }
        },
        textShortcuts.onTranslate?.let {
            composerMenuShortcutItem(
                ComposerShortcut.Translate,
                Modifier
                    .semantics { selected = textShortcuts.translateActive }
                    .then(explain(ComposerShortcut.Translate)),
                onClick = it,
            )
        },
    )
}

/**
 * The menu row lives in a popup window and is gone before dictation starts, so its bounds are
 * converted into the host window and latched for the dictation bubble's entrance.
 */
private class MenuDictationOrigin(
    private val hostView: View,
    private val origin: DictationLauncherOrigin?,
    private val enabled: Boolean,
) {
    private var screenBounds: Rect? = null
    val modifier: Modifier =
        Modifier.onGloballyPositioned { screenBounds = Rect(it.positionOnScreen(), it.size.toSize()) }

    fun latch() {
        val bounds = screenBounds ?: return
        if (!enabled || origin == null) return
        val onScreen = IntArray(2).also(hostView::getLocationOnScreen)
        val inWindow = IntArray(2).also(hostView::getLocationInWindow)
        val windowOrigin = Offset((onScreen[0] - inWindow[0]).toFloat(), (onScreen[1] - inWindow[1]).toFloat())
        origin.launchFrom(bounds.translate(-windowOrigin))
    }
}

/** Remembers dictation handoff origin anchored against the composer's [hostView]. */
@Composable
private fun rememberMenuDictationOrigin(hostView: View): MenuDictationOrigin {
    val origin = LocalDictationLauncherOrigin.current
    val enabled = LocalControlHandoffEndpointCurrent.current
    return remember(hostView, origin, enabled) { MenuDictationOrigin(hostView, origin, enabled) }
}

/** Poll, Sticker and Voice note rows, in menu order. */
@Composable
private fun composerExtraItems(
    onPoll: (() -> Unit)?,
    onSticker: (() -> Unit)?,
    onVoiceNote: (() -> Unit)?,
    explain: @Composable (ComposerShortcut) -> Modifier,
): List<WhiteNoiseMenuItem> =
    listOfNotNull(
        onPoll?.let { composerAttachmentItem(ComposerShortcut.Poll, R.drawable.ic_description, it, explain) },
        onSticker?.let { composerAttachmentItem(ComposerShortcut.Sticker, R.drawable.ic_sticker, it, explain) },
        onVoiceNote?.let {
            // A tap starts a locked take, so the row says "Voice note" rather than the hold gesture's label.
            composerAttachmentItem(
                ComposerShortcut.VoiceNote,
                R.drawable.ic_voice_note,
                it,
                // The long-press text describes the hold gesture, which this row does not use.
                { Modifier },
                R.string.composer_voice_placement,
            )
        },
    )

@Composable
private fun composerAttachmentItem(
    shortcut: ComposerShortcut,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    explain: @Composable (ComposerShortcut) -> Modifier,
    @StringRes label: Int = shortcut.labelRes,
    onOrigin: ((Rect?) -> Unit)? = null,
) = WhiteNoiseMenuItem(
    stringResource(label),
    onClick,
    icon,
    modifier = explain(shortcut),
    onOrigin = onOrigin,
)

/** Adds the GIF search action and its provider disclosure when the build supports it. */
@Composable
private fun composerGiphyItem(
    onSearchGifs: (() -> Unit)?,
    onDismiss: () -> Unit,
): WhiteNoiseMenuItem? {
    if (onSearchGifs == null) return null
    return WhiteNoiseMenuItem(
        stringResource(R.string.giphy_search_title),
        onSearchGifs,
        R.drawable.ic_gif,
        modifier =
            Modifier.explainOnLongPress(
                composerExplanation(R.string.giphy_search_title, R.string.giphy_search_privacy),
                beforeShow = onDismiss,
            ),
    )
}

/** Builds the full ordered list of items rendered inside [ComposerAttachmentMenu]. */
@Composable
@Suppress("LongParameterList")
private fun composerAttachmentMenuItems(
    hostView: View,
    textToolbar: TextToolbar,
    anchorBounds: () -> IntRect,
    onDismiss: () -> Unit,
    onCamera: (() -> Unit)?,
    onGallery: (() -> Unit)?,
    onFiles: (() -> Unit)?,
    onLocation: (() -> Unit)?,
    onUser: (() -> Unit)?,
    onContact: (() -> Unit)?,
    onPoll: (() -> Unit)?,
    onSticker: (() -> Unit)?,
    onVoiceNote: (() -> Unit)?,
    onSearchGifs: (() -> Unit)?,
    onInsertDateTime: (() -> Unit)?,
    textShortcuts: ComposerMenuTextShortcuts,
    onCustomize: (() -> Unit)?,
    onRouteOrigin: (ComposerShortcut, Rect?) -> Unit,
): List<WhiteNoiseMenuItem> {
    // Holding any row closes the menu and explains it; Customize composer is the last row.
    val explain: @Composable (ComposerShortcut) -> Modifier = { shortcut ->
        Modifier.explainOnLongPress(shortcut.explanation(), beforeShow = onDismiss)
    }
    return listOfNotNull(
        onCamera?.let { composerAttachmentItem(ComposerShortcut.Camera, R.drawable.ic_camera, it, explain) },
        onGallery?.let { composerAttachmentItem(ComposerShortcut.Gallery, R.drawable.ic_image, it, explain) },
        onFiles?.let { composerAttachmentItem(ComposerShortcut.Files, R.drawable.ic_description, it, explain) },
        composerGiphyItem(onSearchGifs, onDismiss),
        onLocation?.let {
            composerAttachmentItem(ComposerShortcut.Location, R.drawable.ic_location_on, it, explain) { origin ->
                onRouteOrigin(ComposerShortcut.Location, origin)
            }
        },
        onUser?.let { composerAttachmentItem(ComposerShortcut.Person, R.drawable.ic_person, it, explain) },
        onContact?.let {
            composerAttachmentItem(ComposerShortcut.Contact, R.drawable.ic_person, it, explain) { origin ->
                onRouteOrigin(ComposerShortcut.Contact, origin)
            }
        },
    ) + composerExtraItems(onPoll, onSticker, onVoiceNote, explain) +
        composerMenuTextItems(hostView, textToolbar, textShortcuts, anchorBounds, explain) +
        listOfNotNull(
            composerDateTimeItem(onInsertDateTime, onDismiss),
            onCustomize?.let { composerCustomizeItem(it, onDismiss) },
        )
}

/** Inserts a timezone-aware Markdown timestamp token at the saved draft selection (#5159). */
@Composable
private fun composerDateTimeItem(
    onInsertDateTime: (() -> Unit)?,
    onDismiss: () -> Unit,
): WhiteNoiseMenuItem? {
    if (onInsertDateTime == null) return null
    return WhiteNoiseMenuItem(
        stringResource(R.string.composer_insert_date_time),
        onInsertDateTime,
        R.drawable.ic_schedule,
        modifier =
            Modifier
                .testTag("conversation.attachment.menu.date_time")
                .explainOnLongPress(
                    composerExplanation(
                        R.string.composer_insert_date_time,
                        R.string.explanation_composer_insert_date_time,
                    ),
                    beforeShow = onDismiss,
                ),
    )
}

/** Wires [ComposerAttachmentMenu] and hosts the composer timestamp picker sheet at bar scope. */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerBarAttachmentMenu(
    plus: ComposerPlusMenuActions,
    attachmentSheetState: ComposerAttachmentSheetState,
    draftOverlays: ComposerDraftOverlays,
    hiddenMenuShortcuts: Set<ComposerShortcut>,
    onCustomize: (() -> Unit)?,
    onRouteOrigin: (ComposerShortcut, Rect?) -> Unit,
    overlayBackRegistrar: ComposerOverlayBackRegistrar?,
    openTimestampPicker: () -> Unit,
): @Composable (() -> IntRect, ComposerMenuTextShortcuts) -> Unit =
    { bounds, textShortcuts ->
        ComposerAttachmentMenu(
            onRouteOrigin = onRouteOrigin,
            anchorBounds = bounds,
            expanded = attachmentSheetState.isOpen,
            onDismiss = draftOverlays.guard(attachmentSheetState::dismiss),
            textShortcuts = textShortcuts.onlyHidden(hiddenMenuShortcuts),
            onCustomize = onCustomize,
            onCamera = plus.hidden(ComposerShortcut.Camera),
            onGallery = plus.hidden(ComposerShortcut.Gallery),
            onSearchGifs = plus.hidden(ComposerShortcut.Gif),
            onInsertDateTime = plus.dictationSafe(openTimestampPicker),
            onFiles = plus.hidden(ComposerShortcut.Files),
            onLocation = plus.hidden(ComposerShortcut.Location),
            onUser = plus.hidden(ComposerShortcut.Person),
            onContact = plus.hidden(ComposerShortcut.Contact),
            onPoll = plus.hidden(ComposerShortcut.Poll),
            onSticker = plus.hidden(ComposerShortcut.Sticker),
            onVoiceNote = plus.hidden(ComposerShortcut.VoiceNote),
            overlayBackRegistrar = overlayBackRegistrar,
        )
    }

/** Opens composer customization; holding it explains what customization covers. */
@Composable
private fun composerCustomizeItem(
    onCustomize: () -> Unit,
    onDismiss: () -> Unit,
) = WhiteNoiseMenuItem(
    stringResource(R.string.composer_customize),
    onCustomize,
    R.drawable.ic_tune,
    modifier =
        Modifier
            .testTag("conversation.attachment.menu.customize")
            .explainOnLongPress(
                composerExplanation(R.string.composer_customize, R.string.explanation_composer_customize),
                beforeShow = onDismiss,
            ),
)

@Composable
private fun composerMenuShortcutItem(
    shortcut: ComposerShortcut,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) = WhiteNoiseMenuItem(
    stringResource(shortcut.labelRes),
    onClick,
    shortcut.iconRes,
    modifier = modifier.testTag("conversation.attachment.menu.${shortcut.id}"),
)
