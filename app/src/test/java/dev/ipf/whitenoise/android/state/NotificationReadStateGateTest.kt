package dev.ipf.whitenoise.android.state

import android.os.Looper
import android.os.SystemClock
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Read-state gating of notification candidates: withheld, bounded and retried reads (#2065). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class NotificationReadStateGateTest : NotificationContentRetractionTestBase() {
    /** A candidate MDK already reports deleted never posts, even before anything in its conversation was read. */
    @Test
    fun aDeletedCandidateWithoutAReadMarkerNeverPosts() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                onTimelineMessages = { _, _ ->
                    TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL, deleted = true)), false, false)
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                assertFalse(pumpFor(NO_POST_WINDOW_MS))
            }
        }

    /** A candidate MDK has not projected yet still alerts, even when the conversation shows nothing unread (#2065). */
    @Test
    fun anUnprojectedCandidateStillPosts() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                onChatListRow = { _, _ -> readRow(marker = OLDER_ID) },
                onTimelineMessages = { _, _ -> TimelinePageFfi(listOf(record(OLDER_ID, 12uL)), false, false) },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
            }
        }

    /** A slow reconciliation in one conversation never delays a deletion in another (#3323). */
    @Test
    fun aSlowReconciliationNeverStallsAnotherDeletion() =
        runBlocking {
            val slowGroup = "ef56ab78"
            val release = CountDownLatch(1)
            val slowReading = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                    onTimelineMessages = { _, group ->
                        if (group == slowGroup) {
                            slowReading.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        TimelinePageFfi(listOf(record(MESSAGE_ID, 12uL)), false, false)
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitRuntimeEventSubscription()
                val presenter = LocalNotificationPresenter(context)
                assertTrue(presenter.show(fixture.update.copy(groupIdHex = slowGroup), shortNpub = { "sender" }))
                assertTrue(presenter.show(fixture.update, shortNpub = { "sender" }))
                fixture.emitRuntimeEvent(readStateChanged(slowGroup))
                awaitLatch(slowReading)
                fixture.emitRuntimeEvent(deletion(MESSAGE_ID))
                awaitCardGone()
            } finally {
                release.countDown()
                fixture.close()
            }
        }

    /** A reaction never quotes into the shade from a conversation holding a message hidden on this device (#3323). */
    @Test
    fun aReactionQuoteIsWithheldWhenItsConversationHasAHiddenMessage() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                )
            val reactionKey = LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)
            try {
                fixture.bootstrap()
                val hidden =
                    fixture.runOnMainLooperPumping {
                        fixture.appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, OLDER_ID)
                    }
                assertTrue(hidden)
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = "ef".repeat(32),
                        notificationKey = "reaction:account-a",
                        reactionEmoji = "👍",
                        reactedToPreview = "hidden quoted secret",
                    ),
                )
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (manager().activeNotifications.none { it.tag == reactionKey.tag }) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                val reaction =
                    manager().activeNotifications.first { it.tag == reactionKey.tag && it.id == reactionKey.id }
                assertFalse(
                    reaction.notification.extras
                        .toString()
                        .contains("hidden quoted secret"),
                )
            } finally {
                fixture.close()
            }
        }

    /** A historical local hide alone does not suppress an unrelated new quote in a fresh app-state owner. */
    @Test
    fun aPersistedHideDoesNotPermanentlyDisableReactionQuotes() =
        runBlocking {
            val preferences = context.getSharedPreferences("whitenoise", 0)
            val hideStore = MessageHideSecureStore.create(context, preferences)
            val key = requireNotNull(MessageHidePreferences.preferenceKey(ACCOUNT_REF, GROUP_ID))
            val previous = MessageHidePreferences.readHiddenMessageIdsByKey(hideStore, key)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(AccountSummaryFfi(ACCOUNT_REF, "self", true, false, false, true, false)),
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    emitStartupNotification = false,
                )
            try {
                assertTrue(hideStore.writeHiddenIds(key, setOf(OLDER_ID)))
                fixture.bootstrap()
                assertTrue(OLDER_ID in fixture.appState.hiddenMessageIdsInGroup(ACCOUNT_REF, GROUP_ID))
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = "ef".repeat(32),
                        notificationKey = "reaction:account-a",
                        reactionEmoji = "👍",
                        reactedToPreview = "valid new quote",
                    ),
                )
                val reactionKey = LocalNotificationFormatter.reactionDismissalKey(ACCOUNT_REF, GROUP_ID)
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (
                        manager().activeNotifications.none { it.tag == reactionKey.tag && it.id == reactionKey.id }
                    ) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                val card =
                    manager()
                        .activeNotifications
                        .first { it.tag == reactionKey.tag && it.id == reactionKey.id }
                val extrasText = card.notification.extras.toString()
                assertTrue(extrasText.contains("valid new quote"))
            } finally {
                fixture.close()
                assertTrue(hideStore.writeHiddenIds(key, previous))
            }
        }

    /** A second same-chat message waits for a healthy 200 ms enrichment read and reaches the actual tray. */
    @Test
    fun aSecondMessagePostsWhileTheFirstEnrichmentReadIsInFlight() =
        runBlocking {
            val enrichmentEntered = CountDownLatch(1)
            val releaseEnrichment = CountDownLatch(1)
            val secondPrepared = CountDownLatch(1)
            val outcomes = CopyOnWriteArrayList<String>()
            val fixture = delayedEnrichmentFixture(enrichmentEntered, releaseEnrichment, secondPrepared, outcomes)
            var releaseJob: Job? = null
            try {
                fixture.bootstrap()
                fixture.emitUpdate(fixture.update)
                fixture.awaitNotificationPosted()
                awaitLatch(enrichmentEntered)
                releaseJob =
                    launch(Dispatchers.IO) {
                        check(secondPrepared.await(5, TimeUnit.SECONDS))
                        delay(200)
                        releaseEnrichment.countDown()
                    }
                fixture.emitUpdate(
                    fixture.update.copy(
                        messageIdHex = NEWER_ID,
                        notificationKey = "startup:account-a:$NEWER_ID",
                        previewText = "Second message during enrichment",
                    ),
                )
                withTimeout(AWAIT_TIMEOUT_MS) {
                    while (outcomes.size < 2) {
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                        delay(1L)
                    }
                }
                assertEquals("healthy busy admission must remain eligible", "unread", outcomes[1])
                awaitCardMessageId(NEWER_ID)
                releaseJob.join()
            } finally {
                secondPrepared.countDown()
                releaseEnrichment.countDown()
                releaseJob?.cancelAndJoin()
                fixture.close()
            }
        }

    /** The listener's first row read posts, its enrichment read pauses, and the second first-post read waits. */
    private fun delayedEnrichmentFixture(
        entered: CountDownLatch,
        release: CountDownLatch,
        secondPrepared: CountDownLatch,
        outcomes: MutableList<String>,
    ): NotificationBootstrapTestFixture {
        val reads = AtomicInteger()
        val prepared = AtomicInteger()
        return NotificationBootstrapTestFixture(
            context = context,
            groupIdHex = GROUP_ID,
            messageIdHex = MESSAGE_ID,
            emitStartupNotification = false,
            onChatListRow = { _, _ ->
                if (reads.incrementAndGet() == 2) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                null
            },
            notificationFirstPostTimingObserver = { event ->
                val secondContent =
                    event.stage == NotificationFirstPostTimingStage.ContentComplete && prepared.incrementAndGet() == 2
                if (secondContent) secondPrepared.countDown()
                if (event.stage == NotificationFirstPostTimingStage.CandidateGateComplete) outcomes += event.outcome
            },
        )
    }

    /** A tag match alone could be the first card; require the actual newer message stamped in the platform payload. */
    private suspend fun awaitCardMessageId(messageId: String) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (
                manager().activeNotifications.none {
                    it.tag == cardKey.tag &&
                        it.id == cardKey.id &&
                        it.notification.extras.getString(
                            LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX,
                        ) == messageId
                }
            ) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Slow ordinary relay posts reach WNPerf without a timing observer or push-recovery trace installed. */
    @Test
    fun aNotificationCandidateGateEmitsRealPrivacySafePerformanceEvidence() =
        runBlocking {
            PerformanceDiagnostics.stop()
            assumeTrue(PerformanceDiagnostics.start().available)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    previewText = "Private notification candidate",
                    onChatListRow = { _, _ ->
                        ShadowSystemClock.advanceBy(Duration.ofMillis(150L))
                        null
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                val line =
                    PerformanceDiagnostics.exportLines().single {
                        "op=notification_post phase=notification_candidate_gate" in it
                    }
                assertTrue(line.contains("result=success layer=android"))
                assertFalse(line.contains(ACCOUNT_REF))
                assertFalse(line.contains(GROUP_ID))
                assertFalse(line.contains(MESSAGE_ID))
                assertFalse(line.contains("Private notification candidate"))
            } finally {
                fixture.close()
                PerformanceDiagnostics.stop()
            }
        }

    /** A synchronous binding remains blocked after the gate has returned its two bounded awaits. */
    @Test
    fun aStalledReadStateCheckIsBounded() = assertStalledReadBound(checkNextConversation = false)

    /** The real serial listener posts another chat's message while the first native read is still blocked. */
    @Test
    fun aSecondConversationPostsWhileTheFirstReadIsStalled() = assertStalledReadBound(checkNextConversation = true)

    /** Holds the binding until all deadline and platform assertions finish, then always releases it for cleanup. */
    private fun assertStalledReadBound(checkNextConversation: Boolean) =
        runBlocking {
            val entered = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val completedAtNanos = AtomicLong(0L)
            val release = CountDownLatch(1)
            val trace = StalledReadTrace()
            val nextGroup = "a1b2c3d4"
            val fixture = stalledReadFixture(entered, release, completed, completedAtNanos, trace)
            var startedUptimeMillis = 0L
            var started = 0L
            val productionAttemptMillis = notificationCandidateTimeoutMillis
            notificationCandidateTimeoutMillis = STALLED_READ_ATTEMPT_MS
            try {
                fixture.bootstrap()
                startedUptimeMillis = SystemClock.uptimeMillis()
                started = System.nanoTime()
                trace.record("emit_first")
                fixture.emitUpdate(fixture.update)
                awaitStalledReadLatch(entered, startedUptimeMillis, started)
                trace.record("entered_observed")
                withTimeout(STALLED_READ_BOUND_MS) { awaitStalledReadLatch(completed, startedUptimeMillis, started) }
                val elapsed = (completedAtNanos.get() - started) / 1_000_000
                assertTrue(
                    "the first gate must finish near its two-attempt budget, actual=$elapsed",
                    elapsed < STALLED_READ_BOUND_MS,
                )
                assertFalse(manager().activeNotifications.any { it.tag == cardKey.tag && it.id == cardKey.id })
                if (checkNextConversation) {
                    // The deadline probe has finished, and the first binding stays blocked during normal posting.
                    notificationCandidateTimeoutMillis = productionAttemptMillis
                    trace.record("emit_second")
                    fixture.emitUpdate(fixture.update.copy(groupIdHex = nextGroup))
                    val nextKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, nextGroup)
                    withTimeout(AWAIT_TIMEOUT_MS) {
                        while (manager().activeNotifications.none { it.tag == nextKey.tag && it.id == nextKey.id }) {
                            pumpStalledReadMain(startedUptimeMillis, started)
                            delay(1L)
                        }
                    }
                }
                assertEquals("assertions run before releasing the binding", 1L, release.count)
            } catch (failure: Throwable) {
                trace.reportFailure(failure) {
                    val active = manager().activeNotifications
                    val nextKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, nextGroup)
                    "start_ns=$started start_uptime_ms=$startedUptimeMillis completion_ns=${completedAtNanos.get()} " +
                        "latches=${entered.count}/${completed.count}/${release.count} " +
                        "first_card=${active.any { it.tag == cardKey.tag && it.id == cardKey.id }} " +
                        "second_card=${active.any { it.tag == nextKey.tag && it.id == nextKey.id }}"
                }
                throw failure
            } finally {
                release.countDown()
                notificationCandidateTimeoutMillis = productionAttemptMillis
                fixture.close()
            }
        }

    /** Keeps the real blocking native read and production timing observer while retaining bounded failure evidence. */
    private fun stalledReadFixture(
        entered: CountDownLatch,
        release: CountDownLatch,
        completed: CountDownLatch,
        completedAtNanos: AtomicLong,
        trace: StalledReadTrace,
    ) = NotificationBootstrapTestFixture(
        context = context,
        groupIdHex = GROUP_ID,
        messageIdHex = MESSAGE_ID,
        emitStartupNotification = false,
        onChatListRow = { _, group ->
            val label = if (group == GROUP_ID) "first" else "second"
            trace.record("native_${label}_enter")
            try {
                if (group == GROUP_ID) {
                    entered.countDown()
                    // The test releases the binding only after checking the second conversation.
                    release.await()
                }
                null
            } catch (failure: Throwable) {
                trace.record("native_${label}_error_${failure.javaClass.simpleName}")
                throw failure
            } finally {
                trace.record("native_${label}_exit")
            }
        },
        notificationFirstPostTimingObserver = { event ->
            val observedAtNanos = System.nanoTime()
            if (event.stage == NotificationFirstPostTimingStage.CandidateGateComplete) {
                completedAtNanos.compareAndSet(0L, observedAtNanos)
                completed.countDown()
            }
            trace.record("stage_${event.stage}_${event.outcome}")
        },
    )

    /** Android Handler deadlines advance with real elapsed time rather than one virtual millisecond per poll. */
    private fun pumpStalledReadMain(
        startedUptimeMillis: Long,
        startedNanos: Long,
    ) {
        val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000
        val remainingMillis = (startedUptimeMillis + elapsedMillis - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(remainingMillis))
    }

    /** The stall checks share one clock origin; the general race-checkpoint helper remains unchanged. */
    private suspend fun awaitStalledReadLatch(
        latch: CountDownLatch,
        startedUptimeMillis: Long,
        startedNanos: Long,
    ) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (latch.count > 0L) {
                pumpStalledReadMain(startedUptimeMillis, startedNanos)
                delay(1L)
            }
        }
    }

    /** Fixed-size synthetic stage labels retain both clock domains without changing notification decisions. */
    private class StalledReadTrace {
        private val sequence = AtomicInteger()
        private val events = CopyOnWriteArrayList<String>()

        fun record(label: String) {
            runCatching {
                val index = sequence.getAndIncrement()
                if (index < 32) {
                    events +=
                        "$index $label ns=${System.nanoTime()} uptime_ms=${SystemClock.uptimeMillis()} " +
                        "thread=${Thread.currentThread().name}"
                }
            }
        }

        fun reportFailure(
            failure: Throwable,
            detail: () -> String,
        ) {
            runCatching {
                record("failure_${failure.javaClass.simpleName}")
                val diagnostic = "stalled_read ${detail()}\n${snapshot()}"
                println(diagnostic)
                failure.addSuppressed(AssertionError(diagnostic))
            }
        }

        fun snapshot(): String =
            "main=${Dispatchers.Main} now_ns=${System.nanoTime()} uptime_ms=${SystemClock.uptimeMillis()}\n" +
                events.joinToString("\n")
    }

    /** One failed read-state read is retried within the budget, so a transient failure still alerts (#2065). */
    @Test
    fun aTransientReadStateFailureIsRetried() =
        runBlocking {
            val calls = AtomicInteger(0)
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                onChatListRow = { _, _ ->
                    check(calls.incrementAndGet() > 1) { "transient failure" }
                    null
                },
            ).use { fixture ->
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
            }
        }

    /** An unreadable state after the first post never stops that card's enrichment (#2065). */
    @Test
    fun anUnreadableStateAfterThePostStillEnriches() =
        runBlocking {
            val calls = AtomicInteger(0)
            val releaseFirstRead = CountDownLatch(1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    previewText = "already final",
                    onChatListRow = { _, _ ->
                        check(calls.incrementAndGet() == 1) { "runtime unavailable" }
                        null
                    },
                    // The first sender read times out, so the posted card needs a late correction.
                    keepFirstPostContentDeadline = true,
                    onDisplayName = { _, _ ->
                        releaseFirstRead.await(5, TimeUnit.SECONDS)
                        "Alice"
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitNotificationPosted()
                releaseFirstRead.countDown()
                fixture.awaitSenderDisplayNameCalls(expected = 2)
                assertTrue(cardActive())
            } finally {
                releaseFirstRead.countDown()
                fixture.close()
            }
        }

    private companion object {
        /** A stalled read proves the same two-attempt bound at a tenth of production's 1.5 s per attempt. */
        const val STALLED_READ_ATTEMPT_MS = 150L

        /** Two attempts plus the 1.5 s scheduling margin the original 3 s budget check allowed. */
        const val STALLED_READ_BOUND_MS = 2 * STALLED_READ_ATTEMPT_MS + 1_500L
    }
}
