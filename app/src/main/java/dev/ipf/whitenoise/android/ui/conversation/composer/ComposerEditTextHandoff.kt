package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.testTag
import dev.ipf.whitenoise.android.ui.conversation.LocalComposerEditMotion

/**
 * Tags the editor viewport and suppresses native editor text drawing purely in the draw phase
 * while an edit-flight copy glides from the message bubble into the composer.
 */
internal fun Modifier.composerEditTextHandoff(tag: String): Modifier = testTag(tag).then(ComposerEditTextHandoffElement)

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
