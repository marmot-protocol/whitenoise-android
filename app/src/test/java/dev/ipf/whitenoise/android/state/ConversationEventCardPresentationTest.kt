package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.nostrEventReferences
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.NOTE
import dev.ipf.whitenoise.android.state.EventCardConversationFixture.Companion.SECOND_NOTE
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** Characterizes the extracted owner directly; first-frame tests retain the real controller wiring. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class ConversationEventCardPresentationTest : EventCardLaterPageTestBase() {
    @Test
    fun retiredSessionReturnsTheOriginalPageWithoutConsultingWindowState() {
        EventCardConversationFixture(composeRule, shownPage(), cacheRead = {}).use { fixture ->
            val page = timelinePage(timelineRecord(FIRST_ID, 1uL, plaintext = "nostr:$NOTE"))
            val owner =
                ConversationEventCardPresentation(
                    appState = fixture.appState,
                    conversationAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                    currentScope = { null },
                    latestInstalledPage = { error("retired session must not inspect a window") },
                    shownRecords = { error("retired session must not inspect shown rows") },
                    initialPresentationReady = { error("retired session must not inspect readiness") },
                )
            var result: TimelinePageFfi? = null
            testScope.launch { result = owner.warmLaterPageEventCards(page) }
            fixture.awaitIdleCondition { result != null }
            assertSame(page, result)
            assertEquals(0, fixture.cacheReads.get())
        }
    }

    @Test
    fun newerInstalledWindowIsReadWithinTheSameWarmAndKeepsItsMetadata() {
        val first = timelineRecord(FIRST_ID, 1uL, plaintext = "nostr:$NOTE")
        val second = timelineRecord(SECOND_ID, 2uL, plaintext = "nostr:$SECOND_NOTE")
        val page = timelinePage(first)
        var installed = page
        withBlockedWarm(page, { installed }) { _, getResult, blocked ->
            installed = timelinePage(first.copy(hasReports = true), second)
            blocked.countDown()
            awaitIdleCondition { getResult() != null }
            val warmed = checkNotNull(getResult())
            assertEquals(listOf(FIRST_ID, SECOND_ID), warmed.messages.map { it.messageIdHex })
            assertTrue(warmed.messages.first().hasReports)
            assertTrue(warmed.messages.all { it.contentTokens.blocks.isNotEmpty() })
            assertEquals("each text is parsed once across the replacement", 2, cardParses.get())
            assertEquals("the newer window's extra card is read too", 2, cacheReads.get())
        }
    }

    @Test
    fun budgetKeepsTheCompletedParseButRejectsSnapshotsFromALateCacheRead() {
        val page = timelinePage(timelineRecord(FIRST_ID, 1uL, plaintext = "nostr:$NOTE"))
        withBlockedWarm(page, { page }) { owner, getResult, blocked ->
            advanceMainLooperPast(LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS)
            awaitIdleCondition { getResult() != null }
            val warmed = checkNotNull(getResult())
            val reference = nostrEventReferences(warmed.messages.single().contentTokens).single().reference.stableId
            assertFalse(owner.eventCardSnapshots.isKnown(reference))
            val pendingReads = checkNotNull(testScope.coroutineContext[Job]).children.toList()
            blocked.countDown()
            var readsFinished = false
            testScope.launch {
                pendingReads.forEach { it.join() }
                readsFinished = true
            }
            awaitIdleCondition { readsFinished }
            assertFalse("an abandoned read cannot write after its budget", owner.eventCardSnapshots.isKnown(reference))
            assertTrue(
                "parsed Markdown remains usable",
                warmed.messages
                    .single()
                    .contentTokens.blocks
                    .isNotEmpty(),
            )
        }
    }

    private fun withBlockedWarm(
        page: TimelinePageFfi,
        installedPage: () -> TimelinePageFfi?,
        block: EventCardConversationFixture.(
            ConversationEventCardPresentation,
            () -> TimelinePageFfi?,
            CountDownLatch,
        ) -> Unit,
    ) {
        withLatchedEventCardFixture(shownPage()) { read ->
            val owner =
                ConversationEventCardPresentation(
                    appState = appState,
                    conversationAccountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                    currentScope = { testScope },
                    latestInstalledPage = installedPage,
                    shownRecords = { emptyMap() },
                    initialPresentationReady = { true },
                )
            var result: TimelinePageFfi? = null
            testScope.launch { result = owner.warmLaterPageEventCards(page) }
            awaitIdleCondition { cacheReads.get() >= 1 }
            block(owner, { result }, read)
        }
    }

    private fun shownPage() = timelinePage(timelineRecord(SHOWN_ID, 3uL, plaintext = "plain shown row"))

    private companion object {
        val FIRST_ID = "c1".repeat(32)
        val SECOND_ID = "c2".repeat(32)
        val SHOWN_ID = "d1".repeat(32)
    }
}
