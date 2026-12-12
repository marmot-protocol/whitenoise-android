package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.LocalNotificationContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationFirstPostContentCoordinatorTest {
    @Test
    fun timingOutcomesAreFixedAndPrivacySafe() {
        assertEquals("resolved_before_deadline", NotificationFirstPostContentResult.Resolved("content").timingOutcome())
        assertEquals("timeout_fallback", NotificationFirstPostContentResult.TimedOut.timingOutcome())
        assertEquals("failed_fallback", NotificationFirstPostContentResult.Failed.timingOutcome())
        assertEquals("busy_fallback", NotificationFirstPostContentResult.Busy.timingOutcome())
    }

    @Test
    fun failedContentClaimHandsTheSlotToAWaitingInvite() = assertFailedClaimHandsSlotToWaiter()

    @Test
    fun failedInviteClaimHandsTheSlotToWaitingContent() = assertFailedClaimHandsSlotToWaiter()

    @Test
    fun successfulClaimConsumesTheSlotForEveryWaitingLane() =
        runTest {
            val permit = NotificationLateCorrectionPermit()
            assertTrue(permit.acquire())
            val waiting = async { permit.acquire() }
            runCurrent()
            assertFalse(waiting.isCompleted)
            permit.complete(written = true)
            runCurrent()
            assertFalse(waiting.await())
            assertFalse(permit.acquire())
        }

    @Test
    fun cancelledWaiterLeavesTheRestoredSlotAvailable() =
        runTest {
            val permit = NotificationLateCorrectionPermit()
            assertTrue(permit.acquire())
            val waiter = async { permit.acquire() }
            runCurrent()
            assertFalse(waiter.isCompleted)
            waiter.cancelAndJoin()
            permit.complete(written = false)
            assertTrue(permit.acquire())
            permit.complete(written = true)
            assertFalse(permit.acquire())
        }

    @Test
    fun lateCorrectionRequiresChangedContent() {
        val complete = presentation(body = "final")
        assertEquals(NotificationLateCorrectionPlan.None, notificationLateCorrectionPlan(complete, complete))
        assertEquals(
            NotificationLateCorrectionPlan.Content,
            notificationLateCorrectionPlan(presentation(body = "fallback"), complete),
        )
        assertEquals(
            NotificationLateCorrectionPlan.Content,
            notificationLateCorrectionPlan(complete, presentation(body = "final", recipientAccountSubtext = "Work")),
        )
    }

    @Test
    fun fastResolversShareOneFirstPostBudgetAndReturnCompleteContent() =
        runTest {
            val coordinator = coordinator()
            val stages = mutableListOf<String>()
            val result =
                coordinator.resolve(coordinator.startStage()) {
                    delay(35L)
                    stages += "sender"
                    delay(35L)
                    stages += "markdown"
                    "Alice: hello"
                }
            assertEquals(NotificationFirstPostContentResult.Resolved("Alice: hello"), result)
            assertEquals(listOf("sender", "markdown"), stages)
            assertEquals(70L, testScheduler.currentTime)
        }

    @Test
    fun deadlineIsAbsoluteAcrossResolversInsteadOfRenewedPerResolver() =
        runTest {
            val coordinator = coordinator()
            val completedStages = mutableListOf<String>()
            val result =
                coordinator.resolve(coordinator.startStage()) {
                    delay(60L)
                    completedStages += "sender"
                    delay(60L)
                    completedStages += "markdown"
                    "late"
                }
            assertEquals(NotificationFirstPostContentResult.TimedOut, result)
            assertEquals(listOf("sender"), completedStages)
            assertEquals(100L, testScheduler.currentTime)
        }

    @Test
    fun callerSetupCannotRenewTheContentStageDeadline() {
        assertDelayedDeadline(60L, NotificationFirstPostContentResult.TimedOut, 100L, preAdvanceMs = 40L)
    }

    @Test
    fun completionBeforeTheDeadlineDoesNotUseAnEarlyMargin() =
        assertDelayedDeadline(59L, NotificationFirstPostContentResult.Resolved("on time"), 99L, preAdvanceMs = 40L)

    @Test
    fun completionAtTheDeadlineCannotResolve() =
        runTest {
            var now = 0L
            val coordinator = coordinator(elapsedRealtimeMillis = { now })
            val result =
                coordinator.resolve(coordinator.startStage()) {
                    now = 100L
                    "late"
                }
            assertEquals(NotificationFirstPostContentResult.TimedOut, result)
        }

    @Test
    fun expiredStageDoesNotInvokeTheResolverOrLeakItsPermit() =
        runTest {
            val calls = AtomicInteger(0)
            val coordinator = coordinator()
            val expired = coordinator.startStage()
            advanceTimeBy(100L)
            assertEquals(
                NotificationFirstPostContentResult.TimedOut,
                coordinator.resolve(expired) {
                    calls.incrementAndGet()
                    "must not run"
                },
            )
            assertEquals(0, calls.get())
            assertEquals(
                NotificationFirstPostContentResult.Resolved("fresh"),
                coordinator.resolve(coordinator.startStage()) {
                    calls.incrementAndGet()
                    "fresh"
                },
            )
            assertEquals(1, calls.get())
        }

    @Test
    fun coordinatorSetupCannotStartWorkAfterSpendingTheLastMillisecond() =
        runTest {
            val calls = AtomicInteger(0)
            val clockReads = AtomicInteger(0)
            val coordinator =
                coordinator(
                    elapsedRealtimeMillis = {
                        when (clockReads.getAndIncrement()) {
                            0 -> 0L
                            1, 2 -> 99L
                            else -> 100L
                        }
                    },
                )
            assertEquals(
                NotificationFirstPostContentResult.TimedOut,
                coordinator.resolve(coordinator.startStage()) {
                    calls.incrementAndGet()
                    "must not run"
                },
            )
            assertEquals(0, calls.get())
            assertEquals(
                NotificationFirstPostContentResult.Resolved("fresh"),
                coordinator.resolve(coordinator.startStage()) { "fresh" },
            )
        }

    @Test
    fun stageCannotCrossCoordinatorClockDomains() =
        runTest {
            val calls = AtomicInteger(0)
            val source = coordinator()
            val destination = coordinator()
            val failure =
                runCatching {
                    destination.resolve(source.startStage()) {
                        calls.incrementAndGet()
                        "must not run"
                    }
                }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(0, calls.get())
            assertEquals(
                NotificationFirstPostContentResult.Resolved("own"),
                destination.resolve(destination.startStage()) { "own" },
            )
        }

    @Test
    fun defaultResolverDeadlineLeavesCallerReturnHeadroom() {
        assertDelayedDeadline(76L, NotificationFirstPostContentResult.TimedOut, 75L, useDefault = true)
    }

    @Test
    fun defaultDeadlineAcceptsContentAtSeventyFourMilliseconds() =
        assertDelayedDeadline(74L, NotificationFirstPostContentResult.Resolved("complete"), 74L, useDefault = true)

    @Test
    fun defaultDeadlineRejectsContentAtSeventyFiveMilliseconds() =
        assertDelayedDeadline(75L, NotificationFirstPostContentResult.TimedOut, 75L, useDefault = true)

    @Test
    fun defaultDeadlineIncludesCallerSetup() {
        val timedOut = NotificationFirstPostContentResult.TimedOut
        assertDelayedDeadline(35L, timedOut, 75L, preAdvanceMs = 40L, useDefault = true)
    }

    @Test
    fun resolverFailureSelectsFallbackWithoutEscapingTheCoordinator() =
        runTest {
            val coordinator = coordinator()
            val result =
                coordinator.resolve<String>(coordinator.startStage()) {
                    throw IllegalStateException("local projection unavailable")
                }
            assertEquals(NotificationFirstPostContentResult.Failed, result)
        }

    @Test
    fun callerCancellationCancelsTheAttemptAndReleasesItsPermit() =
        runTest {
            val coordinator = coordinator()
            val attempt = async { coordinator.resolve<String>(coordinator.startStage()) { awaitCancellation() } }
            runCurrent()
            attempt.cancelAndJoin()
            runCurrent()
            assertTrue(attempt.isCancelled)
            assertEquals(
                NotificationFirstPostContentResult.Resolved("next"),
                coordinator.resolve(coordinator.startStage()) { "next" },
            )
        }

    @Test
    fun timedOutBlockingBindingCannotQueueMoreFirstPostWork() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val coordinator = coordinator()
            val first =
                async {
                    coordinator.resolve(coordinator.startStage()) {
                        if (calls.incrementAndGet() == 1) withContext(NonCancellable) { release.await() }
                        "Alice"
                    }
                }
            try {
                runCurrent()
                advanceTimeBy(100L)
                runCurrent()
                assertEquals(NotificationFirstPostContentResult.TimedOut, first.await())
                assertEquals(
                    NotificationFirstPostContentResult.Busy,
                    coordinator.resolve(coordinator.startStage()) { "must not queue" },
                )
                assertEquals(1, calls.get())
            } finally {
                release.complete(Unit)
                runCurrent()
                first.cancelAndJoin()
            }
            assertEquals(
                NotificationFirstPostContentResult.Resolved("Alice"),
                coordinator.resolve(coordinator.startStage()) {
                    calls.incrementAndGet()
                    "Alice"
                },
            )
            assertEquals(2, calls.get())
        }

    private fun assertFailedClaimHandsSlotToWaiter() =
        runTest {
            val permit = NotificationLateCorrectionPermit()
            assertTrue(permit.acquire())
            val waiter = async { permit.acquire() }
            runCurrent()
            assertFalse(waiter.isCompleted)
            permit.complete(written = false)
            runCurrent()
            assertTrue(waiter.await())
            permit.complete(written = true)
            assertFalse(permit.acquire())
        }

    private fun assertDelayedDeadline(
        delayMs: Long,
        expected: NotificationFirstPostContentResult<String>,
        expectedTime: Long,
        preAdvanceMs: Long = 0L,
        useDefault: Boolean = false,
    ) = runTest {
        val coordinator = if (useDefault) defaultCoordinator() else coordinator()
        val stage = coordinator.startStage()
        if (preAdvanceMs > 0L) advanceTimeBy(preAdvanceMs)
        val value = (expected as? NotificationFirstPostContentResult.Resolved)?.value ?: "late"
        val result =
            coordinator.resolve(stage) {
                delay(delayMs)
                value
            }
        assertEquals(expected, result)
        assertEquals(expectedTime, testScheduler.currentTime)
    }

    private fun TestScope.defaultCoordinator() =
        NotificationFirstPostContentCoordinator(
            scope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            elapsedRealtimeMillis = { testScheduler.currentTime },
        )

    private fun TestScope.coordinator(elapsedRealtimeMillis: () -> Long = { testScheduler.currentTime }) =
        NotificationFirstPostContentCoordinator(
            scope = this,
            dispatcher = StandardTestDispatcher(testScheduler),
            elapsedRealtimeMillis = elapsedRealtimeMillis,
            timeoutMillis = 100L,
        )

    private fun presentation(
        body: String,
        recipientAccountSubtext: String? = null,
    ) = NotificationContentPresentation(
        content =
            LocalNotificationContent(
                notificationTag = "account|group",
                notificationId = 0,
                title = "Alice in General",
                body = body,
                senderName = "Alice",
                senderKey = "alice",
                selfName = "Me",
                selfKey = "me",
                isGroupConversation = true,
                conversationTitle = "General",
            ),
        recipientAccountSubtext = recipientAccountSubtext,
    )
}
