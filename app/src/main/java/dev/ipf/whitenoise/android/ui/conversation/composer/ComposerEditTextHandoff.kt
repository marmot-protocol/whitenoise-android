package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Constraints
import dev.ipf.whitenoise.android.ui.conversation.ComposerEditMotion
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion

/** Non-reactive one-shot marker ensuring edit-start focus runs at most once per edit session. */
private class EditFocusAttempt {
    var done = false
}

/**
 * Applies edit prefill and requests focus as soon as the prefilled text commits to the editor,
 * avoiding a full-frame wait before waking a cold keyboard while keeping the first input
 * connection bound to the edited message.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ComposerEditFocusEffect(
    textState: ComposerTextState,
    editingMessageId: String?,
    editingInitialText: String?,
    composerFocus: FocusRequester,
    softwareKeyboardController: SoftwareKeyboardController?,
    onBottomInputChanged: () -> Unit,
) {
    val composerTextEditOwnerId = textState.editOwnerId
    // Also observe a tap cancelled before the first composition of the edit.
    val cancelledBeforeDraw = editingMessageId == null && composerTextEditOwnerId != null
    val focusAttempt = remember(textState, editingMessageId) { EditFocusAttempt() }
    val prefilledReady = editingMessageId != null && composerTextEditOwnerId == editingMessageId
    SideEffect {
        if (prefilledReady && !textState.focusRequestedForEdit && !focusAttempt.done) {
            focusAttempt.done = true
            if (runCatching { composerFocus.requestFocus() }.getOrDefault(false)) {
                softwareKeyboardController?.show()
                textState.focusRequestedForEdit = true
            }
        }
    }
    LaunchedEffect(textState, editingMessageId, cancelledBeforeDraw) {
        if (editingMessageId != null) {
            textState.beginEdit(editingMessageId, editingInitialText.orEmpty())
            onBottomInputChanged()
            if (!textState.focusRequestedForEdit && !focusAttempt.done) {
                focusAttempt.done = true
                if (runCatching { composerFocus.requestFocus() }.getOrDefault(false)) {
                    textState.focusRequestedForEdit = true
                }
                softwareKeyboardController?.show()
            }
        } else {
            textState.finishEdit()
        }
    }
}

/**
 * Wraps the composer's `BasicTextField` change callback so the first genuine user edit immediately
 * cancels an in-flight bubble copy and reveals live editor text (including on floating keyboards).
 */
@Composable
internal fun editTextChange(
    imeSelection: ComposerImeSelection,
    highlightMentionChips: Boolean,
    onValueChange: (TextFieldValue) -> Unit,
): (TextFieldValue) -> Unit {
    val editMotion = LocalComposerEditMotion.current
    val latestOnValueChange = rememberUpdatedState(onValueChange)
    return remember(editMotion, imeSelection, highlightMentionChips) {
        { incoming ->
            val previous = imeSelection.readAcceptedValue().text
            imeSelection.applyValueChange(incoming, highlightMentionChips) { resolved ->
                if (resolved.text != previous) editMotion?.onUserDraftChanged()
                latestOnValueChange.value(resolved)
            }
        }
    }
}

/**
 * Records the untransformed composer surface anchor before applying the edit-handoff graphics layer
 * so the real composer pill chrome glides and fades smoothly inside the morphing bubble without
 * feeding its own translation or scale back into destination coordinates.
 */
internal fun Modifier.composerEditSurfaceHandoff(tag: String): Modifier =
    testTag(tag)
        .then(EditSurfaceAnchorElement)
        .then(EditSurfaceHandoffElement(action = false))

/** The action rows and resize grip sit outside the pill and share its pivot and opacity. */
internal fun Modifier.composerEditActionHandoff(): Modifier = then(EditSurfaceHandoffElement(action = true))

/**
 * Tags the editor viewport and suppresses native editor text drawing purely in the draw phase
 * while an edit-flight copy glides from the message bubble into the composer.
 */
internal fun Modifier.composerEditTextHandoff(tag: String): Modifier = testTag(tag).then(ComposerEditTextHandoffElement)

private data object EditSurfaceAnchorElement : ModifierNodeElement<ComposerEditSurfaceAnchorNode>() {
    /** Creates the node that reports the composer surface bounds to the edit flight. */
    override fun create(): ComposerEditSurfaceAnchorNode = ComposerEditSurfaceAnchorNode()

    /** Stateless element: nothing to update. */
    override fun update(node: ComposerEditSurfaceAnchorNode) = Unit

    /** Names the modifier in the layout inspector. */
    override fun InspectorInfo.inspectableProperties() {
        name = "composerEditSurfaceAnchor"
    }
}

private class ComposerEditSurfaceAnchorNode :
    Modifier.Node(),
    GlobalPositionAwareModifierNode,
    CompositionLocalConsumerModifierNode {
    private var attachedMotion: ComposerEditMotion? = null
    private var lastCoordinates: LayoutCoordinates? = null

    /** Publishes the latest composer surface coordinates as the flight's landing anchor. */
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        val motion = currentValueOf(LocalComposerEditMotion)
        attachedMotion = motion
        lastCoordinates = coordinates
        motion?.surfaceAnchor = coordinates
    }

    /** Clears the anchor only if it is still ours, so a newer composer surface keeps its registration. */
    override fun onDetach() {
        val motion = attachedMotion
        if (motion != null && motion.surfaceAnchor === lastCoordinates) {
            motion.surfaceAnchor = null
        }
        attachedMotion = null
        lastCoordinates = null
    }
}

private data class EditSurfaceHandoffElement(
    val action: Boolean,
) : ModifierNodeElement<ComposerEditSurfaceHandoffNode>() {
    /** Bind the new layer to either the pill or its adjacent action row. */
    override fun create(): ComposerEditSurfaceHandoffNode = ComposerEditSurfaceHandoffNode(action)

    /** Reused layers must follow the pivot of their current role. */
    override fun update(node: ComposerEditSurfaceHandoffNode) {
        node.action = action
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "composerEditSurfaceHandoff"
    }
}

private class ComposerEditSurfaceHandoffNode(
    var action: Boolean,
) : Modifier.Node(),
    LayoutModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            val motion = currentValueOf(LocalComposerEditMotion)
            if (action && motion?.flight == null) {
                placeable.place(0, 0)
                return@layout
            }
            val row = if (action) coordinates else null
            placeable.placeWithLayer(0, 0) {
                val transform = motion?.composerSurfaceTransform(row)
                if (transform != null) {
                    alpha = transform.alpha
                    translationX = transform.translationX
                    translationY = transform.translationY
                    scaleX = transform.scaleX
                    scaleY = transform.scaleY
                }
            }
        }
    }
}

private data object ComposerEditTextHandoffElement : ModifierNodeElement<ComposerEditTextHandoffNode>() {
    /** Install a draw-only filter without replacing the input session. */
    override fun create(): ComposerEditTextHandoffNode = ComposerEditTextHandoffNode()

    /** All state comes from the current host at draw time. */
    override fun update(node: ComposerEditTextHandoffNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "composerEditTextHandoff"
    }
}

private class ComposerEditTextHandoffNode :
    Modifier.Node(),
    DrawModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun ContentDrawScope.draw() {
        if (currentValueOf(LocalComposerEditMotion)?.hidesEditorText == true) return
        drawContent()
    }
}
