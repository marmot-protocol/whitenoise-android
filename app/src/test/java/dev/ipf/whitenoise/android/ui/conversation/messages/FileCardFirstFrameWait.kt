package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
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

/**
 * Waits for the file card tagged [cardTag] to offer its retry. An own file with no cached bytes starts its
 * download on a background dispatcher, so Compose can be idle while the card still shows the download running.
 */
internal fun ComposeTestRule.awaitFileCardRetry(cardTag: String) {
    val retry = hasContentDescription("Tap to retry") and hasAnyAncestor(hasTestTag(cardTag))
    waitUntil(timeoutMillis = FILE_CARD_READY_TIMEOUT_MILLIS) {
        onAllNodes(retry, useUnmergedTree = true).fetchSemanticsNodes().size == 1
    }
}
