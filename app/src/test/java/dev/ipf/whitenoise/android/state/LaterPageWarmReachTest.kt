package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADED
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.LOADING
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.describe
import dev.ipf.whitenoise.android.ui.conversation.nostr.noteBech32
import dev.ipf.whitenoise.android.ui.conversation.prepareNewestEdgeForSend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.absoluteValue

/**
 * Which cards a later page's read reaches (#2238): cards a first page cut short by its budget left unread, and, after
 * a jump, the cards nearest the message jumped to first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class LaterPageWarmReachTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val navigationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Cancels any page or jump still in flight when a test ends. */
    @After
    fun cancelNavigation() {
        navigationScope.cancel()
    }

    /** The next older page reads cards a budget-cut first page left unread, so they compose Loaded. */
    @Test
    fun cardsAFirstPageLeftUnreadAreReadByTheNextPage() {
        val stuck = CountDownLatch(1)
        val reads = AtomicInteger()
        val cards = cardRows(1..MANY_CARDS)
        val inView = cards.takeLast(BATCH).mapTo(HashSet()) { it.messageIdHex }
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(*cards.toTypedArray()).copy(hasMoreBefore = true),
                backwardsPage = timelinePage(timelineRecord(OLDER_ID, 0uL, plaintext = "older"), *cards.toTypedArray()),
                // The first page's second batch never answers; every other read does.
                cacheRead = { if (reads.incrementAndGet() == 2) stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.composesRow = { it in inView }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 2 }
            shadowOf(Looper.getMainLooper()).idleFor(
                Duration.ofMillis(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS + 1L),
            )
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            var advanced: Boolean? = null
            navigationScope.launch { advanced = fixture.controller.loadOlderTimelinePage() }
            fixture.awaitIdleCondition { advanced != null }
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.size >= MANY_CARDS }
            val states = fixture.composed.map(::describe)
            assertFalse("a card the first page left unread composed Loading", LOADING in states)
            assertEquals(MANY_CARDS, states.toSet().size)
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** A far jump reads the batch of cards nearest the target first, not the window's newest. */
    @Test
    fun farJumpReadsTheCardsNearestItsTargetFirst() {
        val stuck = CountDownLatch(1)
        val reads = AtomicInteger()
        val cards = cardRows(1..MANY_CARDS)
        val target = cards.single { it.timelineAt == TARGET_AT }
        val window = timelinePage(*cards.toTypedArray())
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = timelinePage(timelineRecord(NEWEST_ID, NEWEST_AT, plaintext = "plain newest")),
                jumpOutcomes = mutableListOf(ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(window))),
                cacheRead = { if (reads.incrementAndGet() > 1) stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            var landed: MessageAvailability? = null
            navigationScope.launch { landed = fixture.controller.loadMessageAvailability(target.messageIdHex) }
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 2 }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS + 1L))
            fixture.awaitIdleCondition { landed != null && fixture.composed.size >= MANY_CARDS }
            val byDistance =
                compareBy<TimelineMessageRecordFfi> { (it.timelineAt.toLong() - TARGET_AT.toLong()).absoluteValue }
                    .thenByDescending { it.timelineAt }
            val nearest =
                cards
                    .sortedWith(byDistance)
                    .take(BATCH)
                    .mapTo(HashSet()) { "$LOADED ${eventIdOf(it.timelineAt.toInt())}" }
            val loaded =
                fixture.composed
                    .map(::describe)
                    .filter { it.startsWith(LOADED) }
                    .toSet()
            assertEquals("the batch read is the one nearest the target", nearest, loaded)
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Explicit returnToLatest skips pre-commit warming and warms retained evicted cards after publish (#5763). */
    @Test
    fun explicitReturnToLatestCommitsWithoutWaitingOnSlowEventCardWarm() {
        val stuck = CountDownLatch(1)
        val rawCard = cardRows(10..10).single()
        val opening = timelinePage(timelineRecord(OLDER_ID, 1uL, plaintext = "older unread")).copy(hasMoreAfter = true)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            // Keep the row offscreen initially to model a retained already-parsed message whose snapshot was evicted.
            fixture.composesRow = { false }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val parsedDocument = runBlocking { fixture.appState.parseMarkdownOrEmpty(rawCard.plaintext) }
            val retainedCard = rawCard.withMarkdownTokens(parsedDocument)
            val latestPage = timelinePage(retainedCard)
            val latestFrame = MarmotWindowTestFakes.conversationFrame("Timeline group")
            fixture.timelineScript.latestReplies += InstalledConversationWindow(latestPage, latestFrame)

            var returned: Boolean? = null
            navigationScope.launch { returned = fixture.controller.returnToLatestWindow(warmEventCards = false) }
            // Do not advance main looper past LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS; commit must not block on it.
            fixture.awaitIdleCondition { returned == true }
            assertEquals(listOf(retainedCard.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })

            // Once the cache read finishes post-commit, the retained row's evicted snapshot warms before composition.
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            stuck.countDown()
            val expectedEventId = eventIdOf(10)
            fixture.awaitIdleCondition { fixture.controller.eventCardSnapshots.isKnown("event:$expectedEventId") }
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.isNotEmpty() }
            val states = fixture.composed.map(::describe)
            assertFalse("retained evicted card must not compose Loading after post-commit warm", LOADING in states)
            assertEquals(listOf("$LOADED $expectedEventId"), states.distinct())
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** An unloaded Jump to newest commits its latest window while an earlier page is still held warming cards. */
    @Test
    fun explicitReturnToLatestCommitsWhileAnEarlierPageIsHeldInPostCommandCardWarm() {
        val stuck = CountDownLatch(1)
        val olderCard = cardRows(1..1).single()
        val newest = timelineRecord(NEWEST_ID, NEWEST_AT, plaintext = "plain newest")
        val opening =
            timelinePage(timelineRecord(OLDER_ID, 5uL, plaintext = "older unread"))
                .copy(hasMoreBefore = true, hasMoreAfter = true)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                backwardsPage = timelinePage(olderCard, timelineRecord(OLDER_ID, 5uL, plaintext = "older unread")),
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val latestPage = timelinePage(newest)
            val latestFrame = MarmotWindowTestFakes.conversationFrame("Timeline group")
            fixture.timelineScript.latestReplies += InstalledConversationWindow(latestPage, latestFrame)

            var olderFinished = false
            navigationScope.launch {
                fixture.controller.loadOlderTimelinePage()
                olderFinished = true
            }
            // Wait until the older page released the active-call mutex and entered post-command event-card warming.
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 && fixture.controller.isLoadingPage }
            var returned: Boolean? = null
            navigationScope.launch { returned = fixture.controller.returnToLatestWindow(warmEventCards = false) }
            fixture.awaitIdleCondition { returned == true }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            assertEquals(false, olderFinished)
            stuck.countDown()
            fixture.awaitIdleCondition { olderFinished }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            assertFalse(fixture.controller.hasMoreAfterTimeline)
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Passive visible-row anchoring warms cards unlocked so Jump to newest commits right away (#5784). */
    @Test
    fun explicitReturnToLatestCommitsWhileVisibleAnchorIsHeldInCardWarm() {
        val stuck = CountDownLatch(1)
        val anchorCard = cardRows(2..2).single()
        val older = timelineRecord(OLDER_ID, 5uL, plaintext = "older unread")
        val newest = timelineRecord(NEWEST_ID, NEWEST_AT, plaintext = "plain newest")
        val opening = timelinePage(older).copy(hasMoreBefore = true, hasMoreAfter = true)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                anchorPage = timelinePage(anchorCard, older).copy(hasMoreAfter = true),
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val latestPage = timelinePage(newest)
            val latestFrame =
                MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
                    revision = ConversationWindowRevisionFfi("test", 3uL),
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 1u),
                )
            fixture.timelineScript.latestReplies += InstalledConversationWindow(latestPage, latestFrame)

            var anchorFinished = false
            navigationScope.launch {
                fixture.controller.reportVisibleMessage(OLDER_ID)
                anchorFinished = true
            }
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            var returned: Boolean? = null
            navigationScope.launch { returned = fixture.controller.returnToLatestWindow(warmEventCards = false) }
            fixture.awaitIdleCondition { returned == true }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            assertFalse(anchorFinished)
            stuck.countDown()
            fixture.awaitIdleCondition { anchorFinished }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            assertFalse(fixture.controller.hasMoreAfterTimeline)
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Passive parked-window return warms cards unlocked so explicit Jump to newest commits right away (#5784). */
    @Test
    fun explicitReturnToLatestCommitsWhileParkedReturnIsHeldInCardWarm() {
        val stuck = CountDownLatch(1)
        val parkedCard = cardRows(3..3).single()
        val older = timelineRecord(OLDER_ID, 5uL, plaintext = "older unread")
        val newest = timelineRecord(NEWEST_ID, NEWEST_AT, plaintext = "plain newest")
        val opening = timelinePage(older).copy(hasMoreBefore = true, hasMoreAfter = false)
        val openingFrame =
            MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
                revision = ConversationWindowRevisionFfi("test", 1uL),
                anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.RETAINED, 1u),
            )
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                initialWindowFrame = openingFrame,
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val parkedReturnFrame =
                openingFrame.copy(
                    revision = ConversationWindowRevisionFfi("test", 2uL),
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 1u),
                )
            val explicitLatestFrame =
                openingFrame.copy(
                    revision = ConversationWindowRevisionFfi("test", 3uL),
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 1u),
                )
            fixture.timelineScript.latestReplies +=
                InstalledConversationWindow(timelinePage(parkedCard, older), parkedReturnFrame)
            fixture.timelineScript.latestReplies +=
                InstalledConversationWindow(timelinePage(newest), explicitLatestFrame)

            var passiveFinished = false
            navigationScope.launch {
                fixture.controller.returnParkedWindowToLatest(openingFrame.revision)
                passiveFinished = true
            }
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            var returned: Boolean? = null
            navigationScope.launch { returned = fixture.controller.returnToLatestWindow(warmEventCards = false) }
            fixture.awaitIdleCondition { returned == true }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            assertFalse(passiveFinished)
            stuck.countDown()
            fixture.awaitIdleCondition { passiveFinished }
            assertEquals(listOf(newest.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Send reveal skips pre-commit card warming and still warms retained evicted cards post-commit (#5784). */
    @Test
    fun prepareNewestEdgeForSendCommitsWithoutWaitingOnSlowEventCardWarm() {
        val stuck = CountDownLatch(1)
        val rawCard = cardRows(10..10).single()
        val opening = timelinePage(timelineRecord(OLDER_ID, 1uL, plaintext = "older unread")).copy(hasMoreAfter = true)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.composesRow = { false }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val parsedDocument = runBlocking { fixture.appState.parseMarkdownOrEmpty(rawCard.plaintext) }
            val retainedCard = rawCard.withMarkdownTokens(parsedDocument)
            val latestPage = timelinePage(retainedCard)
            val latestFrame =
                MarmotWindowTestFakes.conversationFrame("Timeline group").copy(
                    revision = ConversationWindowRevisionFfi("test", 2uL),
                    anchor = ConversationAnchorOutcomeFfi(ConversationAnchorKindFfi.LATEST, 1u),
                )
            fixture.timelineScript.latestReplies += InstalledConversationWindow(latestPage, latestFrame)

            var prepared: Boolean? = null
            navigationScope.launch { prepared = fixture.controller.prepareNewestEdgeForSend() }
            fixture.awaitIdleCondition { prepared == true }
            assertEquals(listOf(retainedCard.messageIdHex), fixture.controller.timeline.map { it.record.messageIdHex })
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            stuck.countDown()
            val expectedEventId = eventIdOf(10)
            fixture.awaitIdleCondition { fixture.controller.eventCardSnapshots.isKnown("event:$expectedEventId") }
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.isNotEmpty() }
            val states = fixture.composed.map(::describe)
            assertFalse("retained evicted card must not compose Loading after post-commit warm", LOADING in states)
            assertEquals(listOf("$LOADED $expectedEventId"), states.distinct())
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Forward jump walks with warmEventCards = false commit without blocking on slow card reads (#5784). */
    @Test
    fun loadNewerPageWithoutCardWarmCommitsImmediatelyAndWarmsPostCommit() {
        val stuck = CountDownLatch(1)
        val rawCard = cardRows(11..11).single()
        val opening = timelinePage(timelineRecord(OLDER_ID, 1uL, plaintext = "older unread")).copy(hasMoreAfter = true)
        val forwards = mutableListOf<TimelinePageOutcome>()
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage = opening,
                forwardsOutcomes = forwards,
                cacheRead = { stuck.await(NEVER_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            fixture.composesRow = { false }
            fixture.compose()
            fixture.awaitIdleCondition { fixture.controller.hasPreparedInitialPresentation }
            val parsedDocument = runBlocking { fixture.appState.parseMarkdownOrEmpty(rawCard.plaintext) }
            val newerCard = rawCard.withMarkdownTokens(parsedDocument)
            forwards += TimelinePageOutcome.Advanced(timelinePage(timelineRecord(OLDER_ID, 1uL), newerCard))

            var outcome: ConversationPageLoad? = null
            navigationScope.launch {
                outcome =
                    fixture.controller.loadNewerPageInternal(
                        ConversationPagingOrigin.EXPLICIT,
                        warmEventCards = false,
                    )
            }
            fixture.awaitIdleCondition { outcome == ConversationPageLoad.ADVANCED }
            assertEquals(
                listOf(OLDER_ID, newerCard.messageIdHex),
                fixture.controller.timeline.map { it.record.messageIdHex },
            )
            fixture.awaitIdleCondition { fixture.cacheReads.get() >= 1 }
            stuck.countDown()
            val expectedEventId = eventIdOf(11)
            fixture.awaitIdleCondition { fixture.controller.eventCardSnapshots.isKnown("event:$expectedEventId") }
            fixture.composesRow = { true }
            fixture.awaitIdleCondition { fixture.composed.isNotEmpty() }
            val states = fixture.composed.map(::describe)
            assertFalse("newer card must not compose Loading after post-commit warm", LOADING in states)
            assertEquals(listOf("$LOADED $expectedEventId"), states.distinct())
        } finally {
            stuck.countDown()
            fixture.close()
        }
    }

    /** Rows at the times in [times], the row at time `i` naming the card of event [eventIdOf] `i`. */
    private fun cardRows(times: IntRange): List<TimelineMessageRecordFfi> =
        times.map { index ->
            val note = noteBech32(eventIdOf(index))
            timelineRecord(index.toString(16).padStart(64, 'c'), index.toULong(), "nostr:$note")
        }

    private fun eventIdOf(index: Int): String = index.toString(16).padStart(64, '0')

    private companion object {
        val OLDER_ID = "0f".repeat(32)
        val NEWEST_ID = "d1".repeat(32)
        const val MANY_CARDS = 40
        const val BATCH = 16
        const val TARGET_AT = 12uL
        const val NEWEST_AT = 100uL
        const val NEVER_SECONDS = 120L
    }
}
