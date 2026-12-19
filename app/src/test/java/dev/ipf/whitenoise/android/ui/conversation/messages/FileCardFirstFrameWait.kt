package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule

private const val FILE_CARD_TAG_PREFIX = "file-attachment-card:"
private const val FILE_CARD_READY_TIMEOUT_MILLIS = 10_000L

private val fileCard =
    SemanticsMatcher("is a file attachment card") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(FILE_CARD_TAG_PREFIX) == true
    }

/**
 * Waits for the fixture's file cards to enable their actions. Compose idleness does not await the
 * off-main availability check, so a screenshot can otherwise capture the passive cards.
 */
internal fun ComposeTestRule.awaitFileCardActionsReady(expectedCards: Int? = null) {
    waitUntil(timeoutMillis = FILE_CARD_READY_TIMEOUT_MILLIS) {
        val cards = onAllNodes(fileCard, useUnmergedTree = true).fetchSemanticsNodes()
        val composed = if (expectedCards == null) cards.isNotEmpty() else cards.size == expectedCards
        composed && cards.none { SemanticsProperties.Disabled in it.config }
    }
}
