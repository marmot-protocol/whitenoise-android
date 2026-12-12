package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.SECOND_EVENT_ID
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.SECOND_NOTE
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** What the reader sees while a later page's event cards are read before it is applied (#2238). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class LaterPageWarmContinuityTest : EventCardLaterPageTestBase() {
    @Test
    fun farJumpShowsTheJumpedToWindowCompleteWithNoBlankFrame() {
        val read = CountDownLatch(1)
        farJumpConversation(read).useWithLatches(read) {
            compose()
            awaitIdleCondition { controller.hasPreparedInitialPresentation && controller.timeline.size == SHOWN.size }
            val landing = launchLanding()
            awaitIdleCondition { cacheReads.get() >= 1 }
            assertEquals("the transcript stays during the read", SHOWN, timelineMessageIds(controller))
            read.countDown()
            awaitIdleCondition { landing.availability != null }
            assertLandedCompleteOnTheFarWindow(landing)
        }
    }

    @Test
    fun earlyLandingRemainsRetryableUntilItsInitialCardPageIsPublished() {
        withLatchedEventCardFixture(timelinePage(timelineRecord(TARGET_ID, 1uL, plaintext = "nostr:$NOTE"))) { read ->
            compose()
            awaitIdleCondition { cacheReads.get() >= 1 }
            val landing = launchLanding()
            awaitIdleCondition { landing.availability != null }
            assertEquals(MessageAvailability.RETRYABLE, landing.availability)
            assertTrue(TARGET_ID !in timelineMessageIds(controller))
            read.countDown()
            awaitIdleCondition {
                controller.hasPreparedInitialPresentation && TARGET_ID in timelineMessageIds(controller)
            }
            val retried = launchLanding()
            awaitIdleCondition { retried.availability != null }
            assertEquals(MessageAvailability.AVAILABLE, retried.availability)
        }
    }

    @Test
    fun farJumpBeforeTheConversationIsReadyReturnsOnceItsHeldWindowIsShown() {
        val read = CountDownLatch(1)
        val profile = CountDownLatch(1)
        farJumpConversation(read, profileRead = latchedCacheRead(profile)).useWithLatches(read, profile) {
            compose()
            awaitIdleCondition { controller.timeline.size == SHOWN.size }
            assertFalse("the profile read holds readiness", controller.hasPreparedInitialPresentation)
            val landing = launchLanding()
            awaitIdleCondition { controller.isHoldingInitialPageForEventCards && cacheReads.get() >= 1 }
            assertEquals("the transcript stays while the window is held", SHOWN, timelineMessageIds(controller))
            assertNull("the landing returned while its window was held", landing.availability)
            read.countDown()
            profile.countDown()
            awaitIdleCondition { landing.availability != null }
            assertLandedCompleteOnTheFarWindow(landing)
        }
    }

    @Test
    fun ownSendStaysVisibleWhileAWindowCarryingItsEchoIsWarming() {
        val newest = timelineRecord(NEW_A_ID, 1uL, plaintext = "plain newest")
        val card = timelineRecord(FAR_CARD_ID, 2uL, plaintext = "nostr:$NOTE")
        val echo = ownText(ECHO_ID, 3uL)
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest),
            seedOptimistic = { appState ->
                appState.optimisticMessages(
                    ConversationTimelineTestIds.ACCOUNT_REF,
                    ConversationTimelineTestIds.GROUP_ID,
                )["msg:$PENDING_ID"] = pendingBubble(echo)
            },
        ) { read ->
            compose()
            awaitIdleCondition {
                controller.hasPreparedInitialPresentation && PENDING_ID in timelineMessageIds(controller)
            }
            val emittedAt = SystemClock.elapsedRealtime()
            timelineScript.emitWindow(timelinePage(newest, card, echo))
            awaitIdleCondition { drainLiveWindows() && cacheReads.get() >= 1 }
            val rowsDuringRead = timelineMessageIds(controller)
            val readPhase =
                "${describeState()} latchCount=${read.count} rows=$rowsDuringRead " +
                    "sinceEmitMs=${SystemClock.elapsedRealtime() - emittedAt}"
            println("own-send before cache release: $readPhase")
            assertEquals(
                "the send needs exactly one representation: $readPhase",
                1,
                rowsDuringRead.count { it == PENDING_ID || it == ECHO_ID },
            )
            read.countDown()
            awaitIdleCondition { FAR_CARD_ID in timelineMessageIds(controller) }
            val framesFromTheSend = composedOrders.dropWhile { PENDING_ID !in it }
            assertTrue("the send was composed", framesFromTheSend.isNotEmpty())
            framesFromTheSend.forEach { order ->
                assertTrue("the send vanished in $order", PENDING_ID in order || ECHO_ID in order)
            }
            assertEquals(listOf(NEW_A_ID, FAR_CARD_ID, ECHO_ID), timelineMessageIds(controller))
        }
    }

    @Test
    fun newerWindowInstalledDuringTheReadHasItsCardsReadToo() {
        val newest = timelineRecord(NEW_A_ID, 3uL, plaintext = "plain newest")
        val olderCard = timelineRecord(FAR_CARD_ID, 1uL, plaintext = "nostr:$NOTE")
        val newerCard = timelineRecord(TARGET_ID, 2uL, plaintext = "nostr:$SECOND_NOTE")
        withLatchedEventCardFixture(
            snapshotPage = timelinePage(newest).copy(hasMoreBefore = true),
            backwardsPage = timelinePage(olderCard, newest),
        ) { read ->
            openAndAwaitReady()
            var advanced: Boolean? = null
            testScope.launch { advanced = controller.loadOlderTimelinePage() }
            awaitIdleCondition { cacheReads.get() >= 1 }
            timelineScript.installedWindow =
                InstalledConversationWindow(
                    page =
                        timelinePage(olderCard.copy(hasReports = true, sourceEpoch = NEWER_EPOCH), newerCard, newest),
                    frame = MarmotWindowTestFakes.conversationFrame("Timeline group"),
                )
            read.countDown()
            awaitIdleCondition { advanced != null && composed.size >= 2 }
            assertEquals(listOf(FAR_CARD_ID, TARGET_ID, NEW_A_ID), timelineMessageIds(controller))
            assertEquals(
                "no card composes Loading first",
                setOf("$LOADED $EVENT_ID", "$LOADED $SECOND_EVENT_ID"),
                composedCardStates().toSet(),
            )
            val committed = checkNotNull(controller.timelineRecords[FAR_CARD_ID])
            assertTrue("the newer window's metadata survives", committed.hasReports)
            assertEquals(NEWER_EPOCH, committed.sourceEpoch)
            assertTrue("the parsed Markdown was carried", committed.contentTokens.blocks.isNotEmpty())
        }
    }

    private fun farJumpConversation(
        read: CountDownLatch,
        profileRead: () -> Unit = {},
    ): EventCardConversationFixture =
        EventCardConversationFixture(
            composeRule = composeRule,
            snapshotPage =
                timelinePage(
                    timelineRecord(NEW_A_ID, 100uL, plaintext = "newer a"),
                    timelineRecord(NEW_B_ID, 101uL, plaintext = "newer b"),
                ).copy(hasMoreBefore = true),
            jumpOutcomes =
                mutableListOf(
                    ConversationJumpOutcome.Window(
                        TimelinePageOutcome.Advanced(
                            timelinePage(
                                timelineRecord(FAR_PLAIN_ID, 1uL, plaintext = "far plain"),
                                timelineRecord(FAR_CARD_ID, 2uL, plaintext = "nostr:$NOTE"),
                                timelineRecord(TARGET_ID, 3uL, plaintext = "the target"),
                            ).copy(hasMoreAfter = true),
                        ),
                    ),
                ),
            cacheRead = latchedCacheRead(read),
            profileRead = profileRead,
        )

    private fun EventCardConversationFixture.launchLanding(): Landing {
        val landing = Landing()
        testScope.launch {
            val availability = controller.loadMessageAvailability(TARGET_ID)
            landing.targetShownOnReturn = TARGET_ID in timelineMessageIds(controller)
            landing.availability = availability
        }
        return landing
    }

    private fun EventCardConversationFixture.assertLandedCompleteOnTheFarWindow(landing: Landing) {
        val far = listOf(FAR_PLAIN_ID, FAR_CARD_ID, TARGET_ID)
        assertEquals(MessageAvailability.AVAILABLE, landing.availability)
        assertTrue("the landing returned before its target was shown", landing.targetShownOnReturn)
        assertEquals(far, timelineMessageIds(controller))
        assertEquals(listOf(SHOWN, far), composedOrders.dropWhile { it != SHOWN })
        assertEquals(listOf("$LOADED $EVENT_ID"), distinctComposedCardStates())
    }

    private class Landing {
        @Volatile var availability: MessageAvailability? = null

        @Volatile var targetShownOnReturn = false
    }

    private fun ownText(
        messageId: String,
        timelineAt: ULong,
    ): TimelineMessageRecordFfi =
        timelineRecord(messageId, timelineAt, plaintext = "my own words").copy(
            direction = "sent",
            sender = ConversationTimelineTestIds.ACCOUNT_ID,
            clientToken = null,
        )

    private fun pendingBubble(echo: TimelineMessageRecordFfi): TimelineMessage =
        TimelineMessage(
            id = "msg:$PENDING_ID",
            record = TimelineProjector.toAppMessageRecord(echo).copy(messageIdHex = PENDING_ID),
            status = MessageStatus.Pending,
            timelineOrder = 1_000uL,
        )

    private companion object {
        val NEW_A_ID = "d1".repeat(32)
        val NEW_B_ID = "d2".repeat(32)
        val FAR_PLAIN_ID = "c1".repeat(32)
        val FAR_CARD_ID = "c2".repeat(32)
        val TARGET_ID = "c3".repeat(32)
        val ECHO_ID = "e1".repeat(32)
        val PENDING_ID = "f1".repeat(32)
        val SHOWN = listOf(NEW_A_ID, NEW_B_ID)
        const val NEWER_EPOCH = 7uL
    }
}
