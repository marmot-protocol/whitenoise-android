package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.state.AutomaticPagingGuard
import dev.ipf.whitenoise.android.state.CONVERSATION_AUTOMATIC_NEWER_PAGE_ATTEMPTS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationNewerPagingDemandCoverageTest {
    /** A changed raw slice with the same tail stays observable after a suspended collection. */
    @Test
    fun loadsTheNextEdgeWhenARequestSuspendsAcrossItsPublication() =
        runTest {
            val first = NewestEdgeRequest.NewerPage(listOf("old", "tail"), recoveryGeneration = 0)
            val second = NewestEdgeRequest.NewerPage(listOf("inserted", "tail"), recoveryGeneration = 0)
            val demand = mutableStateOf<NewestEdgeRequest?>(first)
            val release = CompletableDeferred<Unit>()
            val requests = mutableListOf<NewestEdgeRequest>()
            backgroundScope.launch {
                collectNewestEdgeRequests({ demand.value }) { request ->
                    requests += request
                    if (request == first) release.await()
                }
            }
            runCurrent()
            assertEquals(listOf(first), requests)

            demand.value = null
            Snapshot.sendApplyNotifications()
            runCurrent()
            demand.value = second
            Snapshot.sendApplyNotifications()
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(first, second), requests)
        }

    /** Transient layout lag keeps the accepted request, while a genuine exit or recovery can rearm it. */
    @Test
    fun waitsForMeasureWithoutRearmingTheSameEdge() =
        runTest {
            val first = NewestEdgeRequest.NewerPage(listOf("edge"), recoveryGeneration = 0)
            val recovered = first.copy(recoveryGeneration = 1)
            val demand = mutableStateOf<NewestEdgeRequest?>(first)
            val requests = mutableListOf<NewestEdgeRequest>()
            backgroundScope.launch {
                collectNewestEdgeRequests({ demand.value }) {
                    requests += it
                }
            }
            runCurrent()

            fun publish(next: NewestEdgeRequest?) {
                demand.value = next
                Snapshot.sendApplyNotifications()
                runCurrent()
            }

            publish(null)
            publish(first)
            assertEquals(listOf(first), requests)

            publish(NewestEdgeRequest.None)
            publish(first)
            publish(recovered)
            assertEquals(listOf(first, NewestEdgeRequest.None, first, recovered), requests)
        }

    /** A stale in-flight request can rearm at the same edge within the automatic retry budget. */
    @Test
    fun retriesAnInterruptedEdgeWithinThePagingBudget() =
        runTest {
            val guard = AutomaticPagingGuard(CONVERSATION_AUTOMATIC_NEWER_PAGE_ATTEMPTS)
            val requests = mutableListOf<NewestEdgeRequest>()
            backgroundScope.launch {
                collectNewestEdgeRequests(
                    readDemand = {
                        if (guard.blocked) {
                            null
                        } else {
                            NewestEdgeRequest.NewerPage(listOf("edge"), guard.recoveryGeneration)
                        }
                    },
                ) { request ->
                    requests += request
                    guard.recordInterruptedRequest()
                }
            }

            repeat(CONVERSATION_AUTOMATIC_NEWER_PAGE_ATTEMPTS + 1) {
                runCurrent()
                Snapshot.sendApplyNotifications()
            }

            val expected =
                List(CONVERSATION_AUTOMATIC_NEWER_PAGE_ATTEMPTS) {
                    NewestEdgeRequest.NewerPage(listOf("edge"), it.toLong())
                }
            assertEquals(expected, requests)
        }
}
