package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Constraints
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion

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
 * Tags the composer pill surface and fades it in purely via its graphics layer while the edited
 * message bubble morphs into its bounds, preventing an empty composer rectangle before landing.
 */
internal fun Modifier.composerEditSurfaceHandoff(tag: String): Modifier = testTag(tag).then(EditSurfaceHandoffElement)

/**
 * Tags the editor viewport and suppresses native editor text drawing purely in the draw phase
 * while an edit-flight copy glides from the message bubble into the composer.
 */
internal fun Modifier.composerEditTextHandoff(tag: String): Modifier = testTag(tag).then(ComposerEditTextHandoffElement)

private data object EditSurfaceHandoffElement : ModifierNodeElement<ComposerEditSurfaceHandoffNode>() {
    override fun create(): ComposerEditSurfaceHandoffNode = ComposerEditSurfaceHandoffNode()

    override fun update(node: ComposerEditSurfaceHandoffNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "composerEditSurfaceHandoff"
    }
}

private class ComposerEditSurfaceHandoffNode :
    Modifier.Node(),
    LayoutModifierNode,
    CompositionLocalConsumerModifierNode {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                alpha = currentValueOf(LocalComposerEditMotion)?.composerSurfaceAlpha ?: 1f
            }
        }
    }
}

private data object ComposerEditTextHandoffElement : ModifierNodeElement<ComposerEditTextHandoffNode>() {
    override fun create(): ComposerEditTextHandoffNode = ComposerEditTextHandoffNode()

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
