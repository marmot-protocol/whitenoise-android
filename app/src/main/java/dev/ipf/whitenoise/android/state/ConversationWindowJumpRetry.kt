package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.delay

/**
 * Retries revision races and window preparation without collapsing them into a missing-target result.
 * An advanced replacement counts as available only after its exact target is installed.
 * Superseded navigation issues no further jumps. A jump already installed by the subscription still
 * needs to publish its page, since the subscription deduplicates the stream echo.
 */
@Suppress("ReturnCount")
internal suspend fun retryConversationWindowJump(
    subscription: ConversationTimelineSubscriptionHandle?,
    messageIdHex: String,
    targetLoaded: () -> Boolean,
    jumpIfActive: suspend (ConversationTimelineSubscriptionHandle, String) -> ConversationJumpOutcome?,
    installPage: suspend (TimelinePageFfi) -> Unit,
    isCurrent: () -> Boolean = { true },
): ConversationWindowJumpResult {
    if (subscription == null) return ConversationWindowJumpResult.RETRYABLE
    repeat(CONVERSATION_JUMP_RETRY_ATTEMPTS) { attempt ->
        if (!isCurrent()) return ConversationWindowJumpResult.RETRYABLE
        val lastAttempt = attempt == CONVERSATION_JUMP_RETRY_ATTEMPTS - 1
        val result =
            when (val jump = jumpIfActive(subscription, messageIdHex)) {
                null -> ConversationWindowJumpResult.RETRYABLE
                ConversationJumpOutcome.Missing -> ConversationWindowJumpResult.MISSING
                ConversationJumpOutcome.Unsupported -> ConversationWindowJumpResult.UNSUPPORTED
                is ConversationJumpOutcome.Window ->
                    when (val outcome = jump.outcome) {
                        is TimelinePageOutcome.Advanced -> {
                            installPage(outcome.page)
                            advancedJumpResult(outcome.page, messageIdHex, lastAttempt, targetLoaded)
                        }
                        is TimelinePageOutcome.Unchanged ->
                            unchangedJumpResult(outcome.reason, lastAttempt, targetLoaded)
                    }
            }
        if (result != null) return result
    }
    return ConversationWindowJumpResult.RETRYABLE
}

/**
 * Settles an installed replacement window, or returns null to jump again. A newer apply of the same window, such as
 * its stream echo, can overtake this commit and publish the target a moment later. A page without the target stays
 * retryable.
 */
@Suppress("ReturnCount")
private suspend fun advancedJumpResult(
    page: TimelinePageFfi,
    messageIdHex: String,
    lastAttempt: Boolean,
    targetLoaded: () -> Boolean,
): ConversationWindowJumpResult? {
    if (targetLoaded()) return ConversationWindowJumpResult.AVAILABLE
    if (page.messages.none { it.messageIdHex == messageIdHex }) return ConversationWindowJumpResult.RETRYABLE
    delay(CONVERSATION_WINDOW_SUPERSEDED_RETRY_MS)
    return when {
        targetLoaded() -> ConversationWindowJumpResult.AVAILABLE
        lastAttempt -> ConversationWindowJumpResult.RETRYABLE
        else -> null
    }
}

/** Settles an unchanged window, or waits out a not-ready or superseded window and returns null to jump again. */
@Suppress("ReturnCount")
private suspend fun unchangedJumpResult(
    reason: ConversationWindowUnchangedReason,
    lastAttempt: Boolean,
    targetLoaded: () -> Boolean,
): ConversationWindowJumpResult? {
    if (targetLoaded()) return ConversationWindowJumpResult.AVAILABLE
    val retry =
        reason == ConversationWindowUnchangedReason.NOT_READY ||
            reason == ConversationWindowUnchangedReason.SUPERSEDED
    if (!retry || lastAttempt) return ConversationWindowJumpResult.RETRYABLE
    delay(
        if (reason == ConversationWindowUnchangedReason.NOT_READY) {
            CONVERSATION_WINDOW_NOT_READY_RETRY_MS
        } else {
            CONVERSATION_WINDOW_SUPERSEDED_RETRY_MS
        },
    )
    return null
}
