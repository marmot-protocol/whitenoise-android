package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion

/**
 * Suppresses native editor text drawing purely in the draw phase while an edit-flight copy is
 * gliding from the message bubble into the composer, avoiding duplicate text and recompositions.
 */
internal fun Modifier.composerEditTextHandoff(): Modifier = this then ComposerEditTextHandoffElement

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
