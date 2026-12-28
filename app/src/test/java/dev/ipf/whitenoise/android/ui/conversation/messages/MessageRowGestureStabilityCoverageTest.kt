package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A message row's pointer modifiers must keep a stable structure while a hold is active.
 * Compose diffs a modifier chain by element type, so conditionally omitting a sibling
 * pointerInput can pair or detach the live long-press node and cancel the held range (#3407).
 */
class MessageRowGestureStabilityCoverageTest {
    @Test
    fun rowGestureHelpersNeverOmitTheirPointerNode() {
        val helpers =
            listOf(
                "ui/common/AnchoredDragSelection.kt" to "longPressOrVerticalDrag",
                // The hold detector installs its node through this helper, so it has to keep the node as well.
                "ui/common/PointerInputWhile.kt" to "pointerInputWhile",
                "ui/common/DirectionalSwipe.kt" to "directionalSwipe",
                "ui/conversation/messages/MessageBubbleDoubleTapSeek.kt" to "observeMessageTextDoubleTap",
            )
        helpers.forEach { (path, function) ->
            val declaration = declaration(source(path), "Modifier.$function")
            assertFalse(
                "$function must not return an unmodified chain when disabled",
                declaration.lines().any { it.trim() == "this" } ||
                    Regex("""\breturn(@\w+)?\s+this\b|\bthis\s+else\b|\belse\s+this\b""")
                        .containsMatchIn(declaration),
            )
            val installs = if (function == "longPressOrVerticalDrag") "pointerInputWhile(" else "pointerInput("
            assertTrue("$function must always install pointerInput", declaration.contains(installs))
        }
    }

    @Test
    fun messageBubbleKeepsTheHoldDetectorMounted() {
        val bubble = source("ui/conversation/messages/MessageBubble.kt")
        assertFalse(
            "the long-press detector must not be an optional modifier",
            Regex("""(else|\bif\s*\([^)]*\))\s*\{?\s*Modifier\.longPressOrVerticalDrag\(""").containsMatchIn(bubble),
        )
        assertTrue(
            Regex("""Modifier\.longPressOrVerticalDrag\(\s*enabled\s*=""").containsMatchIn(bubble),
        )
    }

    /** Returns a function from its signature through its first balanced block, covering expression bodies. */
    private fun declaration(
        source: String,
        function: String,
    ): String {
        val start = source.indexOf("fun $function(")
        val body = source.functionBody(function)
        return source.substring(start, source.indexOf(body, start) + body.length)
    }

    private fun source(path: String): String = mainSource(path)
}
