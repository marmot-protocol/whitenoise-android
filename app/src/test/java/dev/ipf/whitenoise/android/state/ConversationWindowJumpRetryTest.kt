package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** An exact window jump reports a target available only once the installed window actually holds it. */
class ConversationWindowJumpRetryTest {
    /**
     * A jump whose own commit a newer apply of the same window overtook, such as its stream echo, waits for that
     * apply to publish the target instead of offering Retry.
     */
    @Test
    fun jumpOvertakenByANewerApplyOfItsWindowWaitsForTheTarget() =
        runBlocking {
            var published = false
            var jumps = 0

            val result =
                retryConversationWindowJump(
                    subscription = ScriptedConversationTimelineSubscription(snapshotPage = targetPage()),
                    messageIdHex = TARGET_ID,
                    targetLoaded = { published },
                    jumpIfActive = { _, _ ->
                        jumps++
                        ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(targetPage(hasMoreBefore = true)))
                    },
                    installPage = {
                        // The newer apply wins the commit and publishes once this one has returned.
                        launch { published = true }
                    },
                )

            assertEquals(ConversationWindowJumpResult.AVAILABLE, result)
            assertEquals(1, jumps)
        }

    /** A reply tap or a drag during the wait prevents another search jump from moving the window. */
    @Test
    fun supersededNavigationDoesNotJumpAgain() =
        runBlocking {
            var ownsNavigation = true
            var jumps = 0

            val result =
                retryConversationWindowJump(
                    subscription = ScriptedConversationTimelineSubscription(snapshotPage = targetPage()),
                    messageIdHex = TARGET_ID,
                    targetLoaded = { false },
                    jumpIfActive = { _, _ ->
                        jumps++
                        ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(targetPage()))
                    },
                    installPage = { launch { ownsNavigation = false } },
                    isCurrent = { ownsNavigation },
                )

            assertEquals(ConversationWindowJumpResult.RETRYABLE, result)
            assertEquals(1, jumps)
        }

    /** The final jump still waits for an overtaking apply before offering Retry. */
    @Test
    fun overtakenFinalJumpStillWaitsForTheTarget() =
        runBlocking {
            var published = false
            var jumps = 0

            val result =
                retryConversationWindowJump(
                    subscription = ScriptedConversationTimelineSubscription(snapshotPage = targetPage()),
                    messageIdHex = TARGET_ID,
                    targetLoaded = { published },
                    jumpIfActive = { _, _ ->
                        jumps++
                        val outcome =
                            if (jumps < CONVERSATION_JUMP_RETRY_ATTEMPTS) {
                                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.SUPERSEDED, null)
                            } else {
                                TimelinePageOutcome.Advanced(targetPage(hasMoreBefore = true))
                            }
                        ConversationJumpOutcome.Window(outcome)
                    },
                    installPage = { launch { published = true } },
                )

            assertEquals(ConversationWindowJumpResult.AVAILABLE, result)
            assertEquals(CONVERSATION_JUMP_RETRY_ATTEMPTS, jumps)
        }

    /** A replacement window without the target stays retryable without waiting for another apply. */
    @Test
    fun advancedWindowWithoutTheTargetStaysRetryable() =
        runBlocking {
            var jumps = 0

            val result =
                retryConversationWindowJump(
                    subscription = ScriptedConversationTimelineSubscription(snapshotPage = targetPage()),
                    messageIdHex = TARGET_ID,
                    targetLoaded = { false },
                    jumpIfActive = { _, _ ->
                        jumps++
                        ConversationJumpOutcome.Window(
                            TimelinePageOutcome.Advanced(
                                TimelinePageFfi(
                                    messages = listOf(timelineRecord(messageId = OTHER_ID, timelineAt = 50uL)),
                                    hasMoreBefore = true,
                                    hasMoreAfter = false,
                                ),
                            ),
                        )
                    },
                    installPage = {},
                )

            assertEquals(ConversationWindowJumpResult.RETRYABLE, result)
            assertEquals(1, jumps)
        }

    private fun targetPage(hasMoreBefore: Boolean = false) =
        TimelinePageFfi(
            messages = listOf(timelineRecord(messageId = TARGET_ID, timelineAt = 50uL)),
            hasMoreBefore = hasMoreBefore,
            hasMoreAfter = false,
        )

    private companion object {
        val TARGET_ID = "cc".repeat(32)
        val OTHER_ID = "dd".repeat(32)
    }
}
