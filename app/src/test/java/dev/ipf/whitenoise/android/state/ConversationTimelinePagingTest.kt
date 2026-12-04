package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Automatic history paging recovers quietly with bounded demand; explicit navigation keeps its
 * actionable retry. Neither may spin on layout frames or alter unread/navigation state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationTimelinePagingTest {
    /** A window deadline reports TIMED_OUT, arms the older-page retry, and blocks further prefetch. */
    @Test
    fun timedOutOlderPageBlocksPrefetchAndArmsRetry() =
        runBlocking {
            val subscription = subscriptionWith(outcome(ConversationWindowUnchangedReason.TIMED_OUT))
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.TIMED_OUT, load)
                assertTrue(controller.olderPageBlocked)
                assertFalse(controller.isLoadingOlder)
            }
        }

    /** A window that is not ready at first is waited out inside the budget and then advances. */
    @Test
    fun notReadyOlderPageRetriesWithinBudgetThenAdvances() =
        runBlocking {
            val subscription =
                subscriptionWith(
                    outcome(ConversationWindowUnchangedReason.NOT_READY),
                    olderPage(),
                )
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.ADVANCED, load)
                assertFalse(controller.olderPageBlocked)
                assertEquals(2, subscription.backwardsCallCount)
            }
        }

    /** A window that stays not-ready spends the whole budget once, then leaves a retry affordance. */
    @Test
    fun notReadyOlderPageExhaustsBudgetAndBlocks() =
        runBlocking {
            val attempts = CONVERSATION_PAGE_NOT_READY_ATTEMPTS
            val stuck = Array(attempts) { outcome(ConversationWindowUnchangedReason.NOT_READY) }
            val subscription = subscriptionWith(*stuck)
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.NOT_READY, load)
                assertTrue(controller.olderPageBlocked)
                assertEquals(CONVERSATION_PAGE_NOT_READY_ATTEMPTS, subscription.backwardsCallCount)
            }
        }

    /** Retrying after a blocked page clears the block and pages again. */
    @Test
    fun retryAfterABlockedPageClearsTheBlock() =
        runBlocking {
            val subscription =
                subscriptionWith(
                    outcome(ConversationWindowUnchangedReason.TIMED_OUT),
                    olderPage(),
                )
            withController(subscription) { controller ->
                settle()
                assertEquals(ConversationPageLoad.TIMED_OUT, controller.loadOlderPageInternal())
                assertTrue(controller.olderPageBlocked)

                controller.retryLoadFailure()
                settle()

                assertFalse(controller.olderPageBlocked)
            }
        }

    /** One stale revision retries inside the same gesture and reaches the newly installed window. */
    @Test
    fun supersededOlderPageRetriesAndAdvances() =
        runBlocking {
            val subscription =
                subscriptionWith(outcome(ConversationWindowUnchangedReason.SUPERSEDED), olderPage())
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.ADVANCED, load)
                assertEquals(2, subscription.backwardsCallCount)
                assertFalse(controller.olderPageBlocked)
            }
        }

    /** A not-ready streak cannot consume the separate superseded retry budget. */
    @Test
    fun mixedNotReadyAndSupersededPagesStillAdvance() =
        runBlocking {
            val subscription =
                subscriptionWith(
                    *Array(CONVERSATION_PAGE_NOT_READY_ATTEMPTS - 1) {
                        outcome(ConversationWindowUnchangedReason.NOT_READY)
                    },
                    outcome(ConversationWindowUnchangedReason.SUPERSEDED),
                    olderPage(),
                )
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.ADVANCED, load)
                assertEquals(CONVERSATION_PAGE_NOT_READY_ATTEMPTS + 1, subscription.backwardsCallCount)
                assertFalse(controller.olderPageBlocked)
            }
        }

    /** A persistently stale window is bounded and offers the reader a retry. */
    @Test
    fun supersededOlderPageExhaustsBudgetAndArmsRetry() =
        runBlocking {
            val stale =
                Array(CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS) {
                    outcome(ConversationWindowUnchangedReason.SUPERSEDED)
                }
            val subscription = subscriptionWith(*stale, olderPage())
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.FAILED, load)
                assertTrue(controller.olderPageBlocked)
                assertEquals(CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS, subscription.backwardsCallCount)
                controller.retryLoadFailure()
                settle()
                assertFalse(controller.olderPageBlocked)
            }
        }

    /** The oldest visible row is reported as the window anchor before an older page is requested. */
    @Test
    fun olderPageReportsTheAnchorBeforePaging() =
        runBlocking {
            val subscription =
                subscriptionWith(olderPage())
            withController(subscription) { controller ->
                settle()

                controller.loadOlderPageInternal(anchorId = SEED_ID)

                assertEquals(listOf(SEED_ID), subscription.anchorReports)
                assertEquals(
                    listOf("setVisibleAnchor", "paginateBackwards"),
                    subscription.lifecycleEventOrder.filter { it in ANCHOR_THEN_PAGE },
                )
            }
        }

    /** A search jump to an older match anchors each page at the oldest held row, so a capped window moves (#2873). */
    @Test
    fun searchJumpToAnOlderMatchAnchorsAtTheOldestHeldRow() =
        runBlocking {
            val subscription = subscriptionWith(olderPage())
            withController(subscription) { controller ->
                settle()

                val reached =
                    controller.loadSearchResultMessageAvailable(
                        ConversationSearchMatch(messageIdHex = OLDER_ID, timelineAt = 100uL),
                    )

                assertTrue(reached)
                assertEquals(listOf(SEED_ID), subscription.anchorReports)
                assertEquals(
                    listOf("setVisibleAnchor", "paginateBackwards"),
                    subscription.lifecycleEventOrder.filter { it in ANCHOR_THEN_PAGE },
                )
            }
        }

    /** A traversal whose navigation became stale after its first page requests no second page (#4224). */
    @Test
    fun searchTraversalStopsPagingOnceItsNavigationIsStale() =
        runBlocking {
            val subscription = subscriptionWith(olderPage(), olderPage())
            withController(subscription) { controller ->
                settle()
                var checks = 0

                val reached =
                    controller.loadSearchResultMessageAvailable(
                        ConversationSearchMatch(messageIdHex = TARGET_ID, timelineAt = 10uL),
                    ) { checks++ == 0 }

                assertFalse(reached)
                assertEquals(1, subscription.backwardsCallCount)
            }
        }

    /** A row the window no longer retains, such as an optimistic local id, is never sent as an anchor. */
    @Test
    fun unretainedRowIsNeverSentAsAnAnchor() =
        runBlocking {
            val subscription =
                subscriptionWith(olderPage())
            withController(subscription) { controller ->
                settle()

                controller.loadOlderPageInternal(anchorId = "0d2b6c1e-4f6a-4b1e-9c1d-optimistic")

                assertTrue(subscription.anchorReports.isEmpty())
                assertEquals(1, subscription.backwardsCallCount)
            }
        }

    /** A hydrated reply target retries a transient not-ready jump and installs the exact window. */
    @Test
    fun replyTargetRetriesNotReadyJumpAndMaterializes() =
        runBlocking {
            val target = record(TARGET_ID, timelineAt = 50uL)
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpOutcomes =
                        mutableListOf(
                            ConversationJumpOutcome.Window(
                                outcome(ConversationWindowUnchangedReason.NOT_READY),
                            ),
                            ConversationJumpOutcome.Window(
                                TimelinePageOutcome.Advanced(page(listOf(target), hasMoreBefore = true)),
                            ),
                        ),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.AVAILABLE, availability)
                assertEquals(2, subscription.jumpCallCount)
                assertTrue(controller.timeline.any { it.record.messageIdHex == TARGET_ID })
                assertEquals(0, subscription.backwardsCallCount)
            }
        }

    /** A revision race immediately retries against the newest installed window revision. */
    @Test
    fun replyTargetRetriesSupersededJumpAndMaterializes() =
        runBlocking {
            val target = record(TARGET_ID, timelineAt = 50uL)
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpOutcomes =
                        mutableListOf(
                            ConversationJumpOutcome.Window(
                                outcome(ConversationWindowUnchangedReason.SUPERSEDED),
                            ),
                            ConversationJumpOutcome.Window(
                                TimelinePageOutcome.Advanced(page(listOf(target), hasMoreBefore = true)),
                            ),
                        ),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.AVAILABLE, availability)
                assertEquals(2, subscription.jumpCallCount)
                assertEquals(0, subscription.backwardsCallCount)
            }
        }

    /** An advanced replacement that omits the requested id is delayed, never authoritative absence. */
    @Test
    fun replyTargetAdvancedWindowWithoutTargetRemainsRetryable() =
        runBlocking {
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpOutcomes =
                        mutableListOf(
                            ConversationJumpOutcome.Window(
                                TimelinePageOutcome.Advanced(
                                    page(listOf(record(OLDER_ID, timelineAt = 100uL)), hasMoreBefore = true),
                                ),
                            ),
                        ),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.RETRYABLE, availability)
                assertEquals(1, subscription.jumpCallCount)
                assertEquals(0, subscription.backwardsCallCount)
            }
        }

    /**
     * A jump whose own commit a newer apply of the same window overtook, such as its stream echo, waits for that
     * apply to publish the target instead of offering Retry.
     */
    @Test
    fun jumpOvertakenByANewerApplyOfItsWindowWaitsForTheTarget() =
        runBlocking {
            val target = record(TARGET_ID, timelineAt = 50uL)
            var published = false
            var jumps = 0

            val result =
                retryConversationWindowJump(
                    subscription = ScriptedConversationTimelineSubscription(snapshotPage = page(listOf(target))),
                    messageIdHex = TARGET_ID,
                    targetLoaded = { published },
                    jumpIfActive = { _, _ ->
                        jumps++
                        ConversationJumpOutcome.Window(
                            TimelinePageOutcome.Advanced(page(listOf(target), hasMoreBefore = true)),
                        )
                    },
                    installPage = {
                        // The newer apply wins the commit and publishes once this one has returned.
                        launch { published = true }
                    },
                )

            assertEquals(ConversationWindowJumpResult.AVAILABLE, result)
            assertEquals(1, jumps)
        }

    /** A timed-out exact jump is retryable and never falls through to a false missing-target result. */
    @Test
    fun replyTargetTimeoutRemainsRetryable() =
        runBlocking {
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpOutcomes =
                        mutableListOf(
                            ConversationJumpOutcome.Window(
                                outcome(ConversationWindowUnchangedReason.TIMED_OUT),
                            ),
                        ),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.RETRYABLE, availability)
                assertEquals(0, subscription.backwardsCallCount)
            }
        }

    /** An unmodeled native jump failure keeps the loaded window and offers a retry instead of crashing. */
    @Test
    fun replyTargetJumpFailureRemainsRetryable() =
        runBlocking {
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpFailure = IllegalStateException("scripted jump failure"),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.RETRYABLE, availability)
                assertEquals(1, subscription.jumpCallCount)
                assertEquals(0, subscription.backwardsCallCount)
            }
        }

    /** Only an explicit missing-target answer is classified as missing on a real window. */
    @Test
    fun replyTargetExplicitMissingRemainsMissing() =
        runBlocking {
            val subscription =
                ScriptedConversationTimelineSubscription(
                    snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
                    jumpOutcomes = mutableListOf(ConversationJumpOutcome.Missing),
                )
            withController(subscription) { controller ->
                settle()

                val availability = controller.loadMessageAvailability(TARGET_ID)

                assertEquals(MessageAvailability.MISSING, availability)
            }
        }

    /**
     * An automatic older page the engine answers with the rows already held stands the prefetch
     * down after one ask, without arming the failure banner, so the viewport parked on the oldest
     * row cannot re-issue it the moment it finishes (#2727).
     */
    @Test
    fun automaticOlderPageWithoutNewRowsStandsThePrefetchDown() =
        runBlocking {
            val subscription = subscriptionWith(sameWindow(), sameWindow())
            withController(subscription) { controller ->
                settle()

                val first = controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                val second = controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)

                assertEquals(ConversationPageLoad.NO_PROGRESS, first)
                assertEquals(ConversationPageLoad.NO_PROGRESS, second)
                assertTrue(controller.automaticOlderPagingBlocked)
                assertFalse("no older rows is an answer, not a failure to answer", controller.olderPageBlocked)
                assertFalse(controller.isLoadingOlder)
                assertEquals("a stood-down prefetch stops asking the engine", 1, subscription.backwardsCallCount)
            }
        }

    /** The reader's own ask from the header proceeds while the prefetch stands down, and rows release it. */
    @Test
    fun explicitOlderPageProceedsWhileThePrefetchStandsDownAndRowsReleaseIt() =
        runBlocking {
            val subscription = subscriptionWith(sameWindow(), olderPage())
            withController(subscription) { controller ->
                settle()
                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertTrue(controller.automaticOlderPagingBlocked)

                val load = controller.loadOlderPageInternal()

                assertEquals(ConversationPageLoad.ADVANCED, load)
                assertEquals(2, subscription.backwardsCallCount)
                assertFalse("rows that arrived release the block", controller.automaticOlderPagingBlocked)
            }
        }

    /** A deadline keeps the transcript and stands automatic paging down without a retry banner. */
    @Test
    fun automaticOlderDeadlineRecoversQuietly() =
        runBlocking {
            val subscription = subscriptionWith(outcome(ConversationWindowUnchangedReason.TIMED_OUT))
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)

                assertEquals(ConversationPageLoad.TIMED_OUT, load)
                assertFalse(controller.olderPageBlocked)
                assertTrue(controller.automaticOlderPagingBlocked)
                assertNull(controller.error)
                assertTrue(controller.hasMoreBefore)
                assertFalse(controller.isLoadingOlder)
                repeat(5) { controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC) }
                assertEquals(1, subscription.backwardsCallCount)
            }
        }

    /** A stale automatic page also retries within the gesture and can advance history. */
    @Test
    fun supersededAutomaticOlderPageRetriesAndAdvances() =
        runBlocking {
            val subscription = subscriptionWith(outcome(ConversationWindowUnchangedReason.SUPERSEDED), olderPage())
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)

                assertEquals(ConversationPageLoad.ADVANCED, load)
                assertEquals(2, subscription.backwardsCallCount)
                assertFalse(controller.automaticOlderPagingBlocked)
            }
        }

    /** Persistent revision churn stops automatic paging quietly until recovery or a new drag. */
    @Test
    fun exhaustedSupersededAutomaticOlderPageStandsDownQuietly() =
        runBlocking {
            val stale =
                Array(CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS) {
                    outcome(ConversationWindowUnchangedReason.SUPERSEDED)
                }
            val subscription = subscriptionWith(*stale)
            withController(subscription) { controller ->
                settle()

                val load = controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertEquals(ConversationPageLoad.FAILED, load)
                assertFalse(controller.olderPageBlocked)
                assertTrue(controller.automaticOlderPagingBlocked)
                assertNull(controller.error)
                assertEquals(CONVERSATION_PAGE_SUPERSEDED_ATTEMPTS, subscription.backwardsCallCount)
            }
        }

    /** A rebuilt window is a new place in history, so the prefetch may ask again from there. */
    @Test
    fun windowReplacementReleasesTheOlderPrefetch() =
        runBlocking {
            val subscription = subscriptionWith(sameWindow(), olderPage())
            withController(subscription) { controller ->
                settle()
                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertTrue(controller.automaticOlderPagingBlocked)

                controller.testRefreshCurrentTimeline(ConversationTimelineTestIds.ACCOUNT_REF) {
                    page(listOf(record(TARGET_ID, timelineAt = 150uL)), hasMoreBefore = true)
                }
                settle()

                assertFalse("a replaced window releases the prefetch", controller.automaticOlderPagingBlocked)
            }
        }

    /** An authoritative live window is recovery for the older prefetch too. */
    @Test
    fun liveWindowReplacementReleasesTheOlderPrefetch() =
        runBlocking {
            val subscription = subscriptionWith(sameWindow())
            withController(subscription) { controller ->
                settle()
                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertTrue(controller.automaticOlderPagingBlocked)

                awaitConversationCondition { subscription.nextWindowCallCount >= 1 }
                subscription.emitWindow(page(listOf(record(OLDER_ID)), hasMoreBefore = true))
                awaitConversationCondition { subscription.nextWindowCallCount >= 2 }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))

                awaitConversationCondition(timeoutMs = 15_000) { !controller.automaticOlderPagingBlocked }
                assertFalse(controller.automaticOlderPagingBlocked)
            }
        }

    /** Not-ready waits for the receive loop, including across drags; it never polls MDK on a timer. */
    @Test
    fun automaticNotReadyWaitsForReplacementThenResumes() =
        runBlocking {
            val subscription = subscriptionWith(outcome(ConversationWindowUnchangedReason.NOT_READY), olderPage())
            withController(subscription) { controller ->
                val before = controller.timeline.map { it.id }
                assertEquals(
                    ConversationPageLoad.NOT_READY,
                    controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC),
                )
                controller.onOlderPagingGestureStarted()
                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertEquals(1, subscription.backwardsCallCount)
                assertEquals(before, controller.timeline.map { it.id })
                assertNull(controller.error)
                emitWindowAndDrain(subscription, page(listOf(record(SEED_ID, 200uL)), hasMoreBefore = true))
                awaitRecoveryCondition { !controller.automaticOlderPagingBlocked }

                assertEquals(
                    ConversationPageLoad.ADVANCED,
                    controller.loadOlderPageInternal(anchorId = SEED_ID, origin = ConversationPagingOrigin.AUTOMATIC),
                )
                assertEquals(2, subscription.backwardsCallCount)
                assertEquals(listOf(SEED_ID), subscription.anchorReports)
                assertNull(controller.error)
            }
        }

    /** One fresh drag can retry a no-progress edge; layout passes cannot. */
    @Test
    fun newDragReleasesAQuietNoProgressPage() =
        runBlocking {
            val subscription = subscriptionWith(sameWindow(), olderPage())
            withController(subscription) { controller ->
                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)
                assertTrue(controller.automaticOlderPagingBlocked)
                controller.onOlderPagingGestureStarted()

                assertEquals(
                    ConversationPageLoad.ADVANCED,
                    controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC),
                )
                assertEquals(2, subscription.backwardsCallCount)
                assertNull(controller.error)
            }
        }

    /** A recovered older edge cannot dismiss an explicit failure navigating toward newer messages. */
    @Test
    fun olderRecoveryPreservesUnrelatedNewerFailure() =
        runBlocking {
            val subscription = subscriptionWith(olderPage())
            withController(subscription) { controller ->
                controller.reportPageFailure(ConversationSearchPageDirection.NEWER, IllegalStateException())
                val failure = controller.pageError

                controller.loadOlderPageInternal(origin = ConversationPagingOrigin.AUTOMATIC)

                assertSame(failure, controller.pageError)
                assertEquals(ConversationSearchPageDirection.NEWER, controller.failedPageDirection)
            }
        }

    /** A late successful older window removes only its obsolete retry; newer arrivals do not. */
    @Test
    fun liveOlderProgressClearsAnExplicitOlderFailure() =
        runBlocking {
            val subscription = subscriptionWith(outcome(ConversationWindowUnchangedReason.TIMED_OUT))
            withController(subscription) { controller ->
                controller.loadOlderPageInternal()
                assertTrue(controller.olderPageBlocked)
                emitWindowAndDrain(subscription, page(listOf(record(SEED_ID, 200uL), record(TARGET_ID, 300uL)), true))
                awaitRecoveryCondition { controller.timeline.any { it.record.messageIdHex == TARGET_ID } }
                assertTrue(controller.olderPageBlocked)

                emitWindowAndDrain(subscription, page(listOf(record(OLDER_ID, 100uL), record(SEED_ID, 200uL)), true))
                awaitRecoveryCondition { !controller.olderPageBlocked }
                assertNull(controller.pageError)
                assertNull(controller.failedPageDirection)
            }
        }

    /**
     * Every phase a history page can emit is part of the closed WNPerf vocabulary, so a diagnostics
     * session on a tester's device cannot be asked to log a name the schema does not define.
     */
    @Test
    fun historyPagePhasesAreInTheClosedVocabulary() {
        val phases =
            listOf(
                PerformancePhase.PAGE_ANCHOR,
                PerformancePhase.PAGE_WINDOW,
                PerformancePhase.PAGE_APPLY,
                PerformancePhase.PAGE_COMPLETE,
            )

        assertTrue(phases.all { it in PerformancePhase.entries })
        assertEquals(
            listOf("page_anchor", "page_window", "page_apply", "page_complete"),
            phases.map { it.wireName },
        )
        assertEquals("chat_history_page", PerformanceOperation.CHAT_HISTORY_PAGE.wireName)
    }

    /** Advances the paused Android clock while background preparation hands the replacement back. */
    private fun awaitRecoveryCondition(condition: () -> Boolean) {
        awaitConversationCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            condition()
        }
    }

    /** Delivers a replacement and advances the controller's short live-window batching delay. */
    private fun emitWindowAndDrain(
        subscription: ScriptedConversationTimelineSubscription,
        replacement: TimelinePageFfi,
    ) {
        val callsBefore = subscription.nextWindowCallCount
        subscription.emitWindow(replacement)
        awaitConversationCondition { subscription.nextWindowCallCount > callsBefore }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
    }

    /** Builds a subscription seeded with one row that still has older history behind it. */
    private fun subscriptionWith(vararg outcomes: TimelinePageOutcome) =
        ScriptedConversationTimelineSubscription(
            snapshotPage = page(listOf(record(SEED_ID, timelineAt = 200uL)), hasMoreBefore = true),
            backwardsOutcomes = outcomes.toMutableList(),
        )

    /** One older row arriving as a newly installed window. */
    private fun olderPage() = TimelinePageOutcome.Advanced(page(listOf(record(OLDER_ID)), hasMoreBefore = true))

    /** The window the handle already holds, answered again with older history still claimed. */
    private fun sameWindow(): TimelinePageOutcome {
        val heldRows = listOf(record(SEED_ID, timelineAt = 200uL))
        return TimelinePageOutcome.Advanced(page(heldRows, hasMoreBefore = true))
    }

    /** An unchanged outcome that keeps whatever window the handle already holds. */
    private fun outcome(reason: ConversationWindowUnchangedReason) = TimelinePageOutcome.Unchanged(reason, null)

    /** Builds an authoritative page with explicit pagination flags. */
    private fun page(
        messages: List<TimelineMessageRecordFfi>,
        hasMoreBefore: Boolean = false,
    ) = TimelinePageFfi(messages = messages, hasMoreBefore = hasMoreBefore, hasMoreAfter = false)

    /** A plain authoritative chat row, ordered by its own position in history. */
    private fun record(
        messageId: String,
        timelineAt: ULong = 100uL,
    ) = timelineRecord(messageId = messageId, timelineAt = timelineAt)

    /** Drains the main looper so controller startup and Compose state settle. */
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Owns a controller around one scripted subscription and tears it down afterwards. */
    private suspend fun withController(
        subscription: ScriptedConversationTimelineSubscription,
        block: suspend (ConversationController) -> Unit,
    ) {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            // Paging needs both the opening window and its active subscription.
            awaitConversationCondition {
                controller.timelineSubscription === subscription && controller.hasMoreBefore
            }
            block(controller)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    private companion object {
        val SEED_ID = "aa".repeat(32)
        val OLDER_ID = "bb".repeat(32)
        val TARGET_ID = "cc".repeat(32)
        val ANCHOR_THEN_PAGE = setOf("setVisibleAnchor", "paginateBackwards")
    }
}
