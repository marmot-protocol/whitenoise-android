package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.propertyInitializerCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageBatchSelectionComposerGateCoverageTest {
    /** Verifies that batch Reply and the bottom bar share the screen's composer gate. */
    @Test
    fun batchReplyAndBottomBarUseTheSameComposerPresentation() {
        val screen = mainSource("ui/conversation/ConversationScreen.kt").functionBody("ConversationScreen")
        val batchSelectionArguments = screen.propertyInitializerCall("batchSelectionUi")
        val composerInputArguments = screen.propertyInitializerCall("input")
        val composerGateAssignment =
            screen.lineSequence().map(String::trim).singleOrNull { it.startsWith("val composerGate =") }

        assertEquals(
            "The screen must derive the batch reply gate once from the composer presentation",
            "val composerGate = composerPresentation.gate",
            composerGateAssignment,
        )
        assertTrue(
            "Batch selection must receive the shared composer gate",
            batchSelectionArguments.lineSequence().any { it.trim() == "composerGate = composerGate," },
        )
        assertTrue(
            "Bottom bar input must receive the shared composer presentation",
            composerInputArguments.lineSequence().any { it.trim() == "presentation = composerPresentation," },
        )
    }
}
