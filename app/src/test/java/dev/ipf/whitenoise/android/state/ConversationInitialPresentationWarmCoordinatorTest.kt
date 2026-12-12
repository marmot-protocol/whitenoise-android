package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardTimelineRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationInitialPresentationWarmCoordinatorTest {
    @Test
    fun onlyTheNewestPageWarmCanPublishReadiness() =
        runTest {
            val firstWarm = CompletableDeferred<Unit>()
            val secondWarm = CompletableDeferred<Unit>()
            var readyCount = 0
            val coordinator =
                coordinator(
                    profileBudgetMillis = 10_000L,
                    warmProfiles = { if (it.single() == "first") firstWarm.await() else secondWarm.await() },
                    onReady = { readyCount += 1 },
                )
            coordinator.prepare(InitialPresentationWarmWork(listOf("first")))
            runCurrent()
            coordinator.prepare(InitialPresentationWarmWork(listOf("second")))
            runCurrent()
            secondWarm.complete(Unit)
            runCurrent()
            firstWarm.complete(Unit)
            runCurrent()
            assertEquals(1, readyCount)
        }

    @Test
    fun warmBudgetReleasesNavigationWhenLocalProfileReadsAreSlow() =
        runTest {
            var readyCount = 0
            val coordinator = coordinator(warmProfiles = { awaitCancellation() }, onReady = { readyCount += 1 })
            coordinator.prepare(InitialPresentationWarmWork(listOf("slow")))
            runCurrent()
            advanceAndRun(99L)
            assertEquals(0, readyCount)
            advanceAndRun(1L)
            assertEquals(1, readyCount)
        }

    @Test
    fun supersededWarmCannotRestartTheTotalNavigationBudget() =
        runTest {
            var readyCount = 0
            val coordinator = coordinator(warmProfiles = { awaitCancellation() }, onReady = { readyCount += 1 })
            coordinator.prepare(InitialPresentationWarmWork(listOf("first")))
            runCurrent()
            advanceTimeBy(90L)
            coordinator.prepare(InitialPresentationWarmWork(listOf("second")))
            runCurrent()
            advanceAndRun(10L)
            assertEquals(1, readyCount)
        }

    @Test
    fun eventCardRecordsAloneHoldReadinessUntilTheirWarmCompletes() =
        runTest {
            val cardWarm = CompletableDeferred<Unit>()
            var warmed: InitialPresentationWarmWork? = null
            var readyCount = 0
            val coordinator =
                coordinator(warmEventCards = {
                    warmed = it
                    cardWarm.await()
                }, onReady = { readyCount += 1 })
            val work = InitialPresentationWarmWork(emptyList(), eventCardRecords = listOf(cardRecord()))
            coordinator.prepare(work)
            runCurrent()
            assertEquals(0, readyCount)
            cardWarm.complete(Unit)
            runCurrent()
            assertEquals(work, warmed)
            assertEquals(1, readyCount)
        }

    @Test
    fun profileBudgetExpiryDoesNotCancelTheCardWarm() =
        runTest {
            var cardWarmFinishedAt: Long? = null
            var readyAt: Long? = null
            val coordinator =
                coordinator(
                    warmProfiles = { awaitCancellation() },
                    warmEventCards = {
                        delay(SLOW_CARD_READ_MILLIS)
                        cardWarmFinishedAt = currentTime
                    },
                    onReady = { readyAt = currentTime },
                )
            coordinator.prepare(InitialPresentationWarmWork(listOf("sender"), eventCardRecords = listOf(cardRecord())))
            advanceAndRun(INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS + 1L)
            assertEquals(null, readyAt)
            advanceAndRun(SLOW_CARD_READ_MILLIS)
            assertEquals(SLOW_CARD_READ_MILLIS, cardWarmFinishedAt)
            assertEquals(SLOW_CARD_READ_MILLIS, readyAt)
        }

    @Test
    fun cardBudgetBoundsANeverSettlingCardWarm() =
        runTest {
            var readyAt: Long? = null
            val coordinator = coordinator(warmEventCards = { awaitCancellation() }, onReady = { readyAt = currentTime })
            coordinator.prepare(InitialPresentationWarmWork(emptyList(), eventCardRecords = listOf(cardRecord())))
            advanceAndRun(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS - 1L)
            assertEquals(null, readyAt)
            advanceAndRun(1L)
            assertEquals(INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS, readyAt)
        }

    @Test
    fun awaitReadyResumesAfterReadinessIsPublished() =
        runTest {
            val warm = CompletableDeferred<Unit>()
            var published = false
            val coordinator = coordinator(warmProfiles = { warm.await() }, onReady = { published = true })
            coordinator.prepare(InitialPresentationWarmWork(listOf("slow")))
            var sawPublished: Boolean? = null
            launch {
                coordinator.awaitReady()
                sawPublished = published
            }
            runCurrent()
            assertEquals(null, sawPublished)
            warm.complete(Unit)
            runCurrent()
            assertEquals(true, sawPublished)
        }

    @Test
    fun awaitReadyReturnsWhenTheScopeEnds() =
        runTest {
            val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val coordinator =
                ConversationInitialPresentationWarmCoordinator(owner, warmProfiles = { awaitCancellation() }, {}, {})
            coordinator.prepare(InitialPresentationWarmWork(listOf("slow")))
            var released = false
            launch {
                coordinator.awaitReady()
                released = true
            }
            runCurrent()
            assertFalse(released)
            owner.cancel()
            runCurrent()
            assertTrue(released)
        }

    @Test
    fun displayThumbnailsAreCachedBeforeReadinessIsPublished() =
        runTest {
            val read = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            var warmed: List<InitialThumbnailTarget>? = null
            val coordinator =
                coordinator(
                    warmDisplayThumbnails = {
                        warmed = it
                        read.await()
                        events += "thumbnails cached"
                    },
                    onReady = { events += "ready" },
                )
            coordinator.prepare(InitialPresentationWarmWork(emptyList(), displayThumbnails = thumbnails()))
            runCurrent()
            assertEquals(emptyList<String>(), events)
            read.complete(Unit)
            runCurrent()
            assertEquals(thumbnails(), warmed)
            assertEquals(listOf("thumbnails cached", "ready"), events)
        }

    @Test
    fun aNeverSettlingThumbnailReadStillPublishesAtTheProfileBudget() =
        runTest {
            var readyAt: Long? = null
            var thumbnailWarmCancelled = false
            val coordinator =
                coordinator(
                    warmDisplayThumbnails = {
                        try {
                            awaitCancellation()
                        } finally {
                            thumbnailWarmCancelled = true
                        }
                    },
                    onReady = { readyAt = currentTime },
                )
            coordinator.prepare(InitialPresentationWarmWork(listOf("sender"), displayThumbnails = thumbnails()))
            advanceAndRun(INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS - 1L)
            assertEquals(null, readyAt)
            advanceAndRun(1L)
            assertEquals(INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS, readyAt)
            assertTrue(thumbnailWarmCancelled)
        }

    @Test
    fun aFailedThumbnailReadDoesNotCancelTheProfileWarm() =
        runTest {
            val profiles = CompletableDeferred<Unit>()
            var profilesWarmed = false
            var readyCount = 0
            val coordinator =
                coordinator(
                    profileBudgetMillis = 10_000L,
                    warmProfiles = {
                        profiles.await()
                        profilesWarmed = true
                    },
                    warmDisplayThumbnails = { error("synthetic read failure") },
                    onReady = { readyCount += 1 },
                )
            coordinator.prepare(InitialPresentationWarmWork(listOf("sender"), displayThumbnails = thumbnails()))
            runCurrent()
            assertEquals(0, readyCount)
            profiles.complete(Unit)
            runCurrent()
            assertTrue(profilesWarmed)
            assertEquals(1, readyCount)
        }

    private fun TestScope.advanceAndRun(delayMillis: Long) {
        advanceTimeBy(delayMillis)
        runCurrent()
    }

    private fun TestScope.coordinator(
        warmProfiles: suspend (List<String>) -> Unit = {},
        warmEventCards: suspend (InitialPresentationWarmWork) -> Unit = {},
        warmDisplayThumbnails: suspend (List<InitialThumbnailTarget>) -> Unit = {},
        onReady: () -> Unit,
        profileBudgetMillis: Long = INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS,
    ) = ConversationInitialPresentationWarmCoordinator(
        scope = this as CoroutineScope,
        warmProfiles = warmProfiles,
        warmEventCards = warmEventCards,
        onReady = onReady,
        warmDisplayThumbnails = warmDisplayThumbnails,
        profileBudgetMillis = profileBudgetMillis,
    )

    private fun thumbnails(): List<InitialThumbnailTarget> =
        listOf(
            InitialThumbnailTarget("m", 0, MediaDownloadIntegrationFixture.reference(0)),
        )

    private fun cardRecord(): TimelineMessageRecordFfi = eventCardTimelineRecord("m", "nostr:note1example")

    private companion object {
        const val SLOW_CARD_READ_MILLIS = 400L
    }
}
