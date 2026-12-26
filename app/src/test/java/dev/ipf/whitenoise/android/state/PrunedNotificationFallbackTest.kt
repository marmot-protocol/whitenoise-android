package dev.ipf.whitenoise.android.state

import android.app.Notification
import androidx.core.app.NotificationManagerCompat
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.EXTRA_PAYLOAD_REVISION
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.NotificationPostPacer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Covers deletion-reconciliation tray faults, real unreadable-tray fallback, and same-generation renames. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class PrunedNotificationFallbackTest : NotificationCandidateRetryTestBase() {
    /** A throwing tray read during deletion reconciliation still cancels a posted card this process tracks. */
    @Test
    fun aThrowingTrayReadDuringDeletionStillCancelsTrackedCard() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            val presenter =
                LocalNotificationPresenter(
                    context,
                    activeNotificationsProvider = { error("tray read failed") },
                )
            assertTrue(
                presenter.reconciler.reconcileConversationContent(ACCOUNT_REF, GROUP_ID, true) { _, _ -> false },
            )
            assertFalse("deletion reconciliation must cancel a tracked card even when tray read throws", cardActive())
        }

    /** A real unreadable-tray fallback via removePrunedNotificationContent cancels an unchecked in-flight write. */
    @Test
    fun unreadableTrayFallbackViaRemovePrunedCancelsUncheckedWrite() =
        withStoredRows { fixture ->
            val enteredWrite = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            ConversationCardPostSynchronizer.testHook =
                object : dev.ipf.whitenoise.android.notifications.ConversationCardTestHook {
                    override fun onBarrier(
                        op: ConversationCardOp,
                        barrier: ConversationCardBarrier,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        if (op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE) {
                            enteredWrite.complete(Unit)
                            kotlinx.coroutines.runBlocking { releaseWrite.await() }
                        }
                    }

                    override fun onAwaitingLock(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        if (op == ConversationCardOp.DISMISS_CANCEL &&
                            notificationTag == cardKey.tag &&
                            notificationId == cardKey.id
                        ) {
                            releaseWrite.complete(Unit)
                        }
                    }
                }
            usePresenter(
                fixture,
                LocalNotificationPresenter(
                    context,
                    activeNotificationsProvider = { error("tray unreadable") },
                ),
            )
            var write: kotlinx.coroutines.Deferred<Boolean>? = null
            try {
                write =
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.DEFAULT) {
                        LocalNotificationPresenter(context)
                            .show(fixture.message(OLDER_ID, PRUNED_TEXT), redactContent = false) { "sender" }
                    }
                awaitMain("in-flight show reaches AFTER_WRITE barrier") {
                    enteredWrite.isCompleted || write.isCompleted
                }
                assertTrue("in-flight show exited before reaching AFTER_WRITE barrier", enteredWrite.isCompleted)
                val boundary =
                    requireNotNull(
                        fixture.appState.localNotificationPresenter.retirement
                            .captureConversationDismissal(ACCOUNT_REF, GROUP_ID, endsWaits = false),
                    )
                fixture.appState.removePrunedNotificationContent(boundary)
                releaseWrite.complete(Unit)
                assertFalse("unreadable-tray fallback must cancel unchecked write", write.await())
                assertFalse(cardActive())
            } finally {
                releaseWrite.complete(Unit)
                write?.cancel()
                write?.join()
                ConversationCardPostSynchronizer.testHook = null
            }
        }

    /** A contact rename rewriting a failed card with the same generation is still cancelled by targeted fallback. */
    @Test
    fun aContactRenameRewritingAFailedCardIsStillCancelledByFallback() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val rewriteAttempts = AtomicInteger(0)
            val renamed = AtomicBoolean(false)
            ConversationCardPostSynchronizer.testHook =
                object : dev.ipf.whitenoise.android.notifications.ConversationCardTestHook {
                    override fun onAwaitingLock(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        val onMessageCard =
                            op == ConversationCardOp.DISMISS_CANCEL &&
                                notificationTag == cardKey.tag &&
                                notificationId == cardKey.id
                        if (onMessageCard && rewriteAttempts.get() >= 3 && renamed.compareAndSet(false, true)) {
                            val current = requireNotNull(liveCard(cardKey)).clone()
                            val compat = NotificationManagerCompat.from(context)
                            LocalNotificationPresenter(context)
                                .publisher
                                .postNotificationSafely(compat, cardKey.tag, cardKey.id, current)
                        }
                    }
                }
            try {
                usePresenter(
                    fixture,
                    LocalNotificationPresenter(
                        context,
                        notificationPoster = { _, _, _, _ ->
                            rewriteAttempts.incrementAndGet()
                            error("rewrite failed")
                        },
                    ),
                )
                timeline.set(listOf(record(MESSAGE_ID, 12uL)))
                sweep(fixture)
            } finally {
                ConversationCardPostSynchronizer.testHook = null
            }
            assertTrue("same-generation rename must have rewritten the failed card", renamed.get())
            assertFalse("targeted fallback must still cancel a renamed card carrying expired text", cardActive())
            assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))
        }

    /** Deleting a surviving entry while a sweep rewrite waits for pacing leaves only the remaining entry visible. */
    @Test
    fun aDeletionDuringSweepPacingLeavesOnlyTheSurvivingEntry() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MIDDLE_ID, MIDDLE_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(listOf(record(MIDDLE_ID, 12uL), record(MESSAGE_ID, 13uL)))
            val clock = AtomicLong(1_000L)
            val deletedDuringPace = AtomicBoolean(false)
            val pacer =
                NotificationPostPacer(
                    refillIntervalMillis = 10L,
                    burstCapacity = 1,
                    nowMillis = clock::get,
                    sleep = { millis ->
                        clock.addAndGet(millis)
                        if (deletedDuringPace.compareAndSet(false, true)) {
                            fixture.appState.retractNotificationContent(
                                RemovedNotificationMessage(ACCOUNT_REF, GROUP_ID, MIDDLE_ID),
                            )
                        }
                    },
                )
            pacer.awaitSlot()
            usePresenter(fixture, LocalNotificationPresenter(context, postPacer = pacer))
            sweep(fixture)
            assertTrue("concurrent deletion must run during sweep pacing", deletedDuringPace.get())
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertFalse(activeCardText().orEmpty().contains(MIDDLE_TEXT))
            assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))
        }

    /** When Android sheds a late post on the final sweep pass, fallback still cancels the older expired tray card. */
    @Test
    fun aShedLatePostOnLastSweepPassStillCancelsExpiredTrayCard() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(emptyList())
            val cardLocks = AtomicInteger(0)
            val shedGenerations = AtomicInteger(0)
            ConversationCardPostSynchronizer.testHook =
                object : ConversationCardTestHook {
                    override fun onLockAcquired(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        val isTargetCard =
                            op == ConversationCardOp.DISMISS_CANCEL &&
                                notificationTag == cardKey.tag &&
                                notificationId == cardKey.id
                        if (isTargetCard && cardLocks.incrementAndGet() in listOf(1, 3, 5)) {
                            val gen = "shed-late-gen-${shedGenerations.incrementAndGet()}"
                            ConversationCardPostedRegistry.markPosted(
                                notificationTag = cardKey.tag,
                                notificationId = cardKey.id,
                                generationId = gen,
                                payload =
                                    ConversationCardPostedRegistry.PayloadSnapshot(
                                        ConversationCardPostedRegistry.newPayloadRevision(),
                                        setOf(MESSAGE_ID),
                                    ),
                            )
                        }
                    }
                }
            try {
                sweep(fixture)
            } finally {
                ConversationCardPostSynchronizer.testHook = null
            }
            assertEquals("three shed generations must hold the sweep to its 6-pass cap", 3, shedGenerations.get())
            assertFalse("fallback must cancel expired tray card when late post was shed", cardActive())
            assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))
        }

    /** A clean first post accepted between a failed locked tray read and fallback is rechecked and spared. */
    @Test
    fun aCleanFirstPostAfterFailedLockedReadIsRecheckedAndSpared() =
        withStoredRows { fixture ->
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            val lockedKey = AtomicReference<NotificationDismissalKey?>(null)
            val failedReads = AtomicInteger(0)
            val cleanPosted = AtomicBoolean(false)
            ConversationCardPostSynchronizer.testHook =
                object : ConversationCardTestHook {
                    override fun onAwaitingLock(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        val afterCardFailed =
                            op == ConversationCardOp.DISMISS_CANCEL && notificationId != cardKey.id
                        if (afterCardFailed && failedReads.get() >= 3 && cleanPosted.compareAndSet(false, true)) {
                            kotlinx.coroutines.runBlocking {
                                show(fixture.message(MESSAGE_ID, NEWER_TEXT))
                            }
                        }
                    }

                    override fun onLockAcquired(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        if (op == ConversationCardOp.DISMISS_CANCEL) {
                            lockedKey.set(NotificationDismissalKey(notificationTag, notificationId))
                        }
                    }

                    override fun onLockReleased(
                        op: ConversationCardOp,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        if (op == ConversationCardOp.DISMISS_CANCEL) lockedKey.set(null)
                    }
                }
            try {
                usePresenter(
                    fixture,
                    LocalNotificationPresenter(
                        context,
                        activeNotificationsProvider = { nm ->
                            if (lockedKey.get() == cardKey && failedReads.get() < 3) {
                                failedReads.incrementAndGet()
                                error("locked tray read failed")
                            }
                            nm.activeNotifications
                        },
                    ),
                )
                sweep(fixture)
            } finally {
                ConversationCardPostSynchronizer.testHook = null
            }
            assertTrue("clean first post must have landed before fallback", cleanPosted.get())
            assertEquals(listOf(NEWER_TEXT), cardMessages())
        }

    /** Unrelated registry eviction must not drop storage-verified entries on a pre-restart card during a sweep. */
    @Test
    fun unrelatedRegistryEvictionStillKeepsVerifiedPreRestartEntriesOnSweep() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val preRestartCard = requireNotNull(liveCard(cardKey)).clone()
            preRestartCard.extras.putString(EXTRA_PAYLOAD_REVISION, "earlier-process:1")
            manager().notify(cardKey.tag, cardKey.id, preRestartCard)
            ConversationCardPostedRegistry.resetForTests()
            repeat(300) { idx ->
                ConversationCardPostedRegistry.markPosted(
                    notificationTag = "unrelated|$idx",
                    notificationId = idx + 1,
                    generationId = "unrelated-gen-$idx",
                    payload =
                        ConversationCardPostedRegistry.PayloadSnapshot(
                            ConversationCardPostedRegistry.newPayloadRevision(),
                            setOf("unrelated-msg-$idx"),
                        ),
                )
            }
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))
        }

    /** An eviction failure in one swept group must not skip pruned-notification cleanup for captured groups. */
    @Test
    fun evictionFailureStillRunsPrunedNotificationCleanup() =
        withStoredRows { fixture ->
            val otherGroupId = "22".repeat(32)
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            val outcomes =
                listOf(GROUP_ID, otherGroupId).map { gid ->
                    RetentionSweepGroupOutcomeFfi(gid, RetentionSweepStatusFfi.PRUNED, 1uL, 0uL, emptyList(), null)
                }
            val failed =
                runCatching {
                    fixture.appState.applyRetentionSweepOutcomes(
                        ACCOUNT_REF,
                        outcomes,
                        handledGroupIdHex = otherGroupId,
                        onHandledMediaEviction = { error("eviction failed") },
                    )
                }.isFailure
            assertTrue("eviction error must still propagate", failed)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))
        }

    /** Runs [block] against a fixture backed by [timeline]. */
    private fun withStoredRows(block: suspend (NotificationBootstrapTestFixture) -> Unit) =
        withFixture(onTimelineQuery = { _, query -> steppedPage(query, timeline.get()) }, block = block)

    /** Replaces [fixture]'s notification presenter with [presenter] for tray or poster fault injection. */
    private fun usePresenter(
        fixture: NotificationBootstrapTestFixture,
        presenter: LocalNotificationPresenter,
    ) = WhiteNoiseAppState::class.java
        .getDeclaredField("localNotificationPresenter")
        .apply { isAccessible = true }
        .set(fixture.appState, presenter)

    /** Posts [update] directly into the test notification tray. */
    private suspend fun show(update: NotificationUpdateFfi) =
        assertTrue(LocalNotificationPresenter(context).show(update, redactContent = false, shortNpub = { "sender" }))

    /** Applies a single pruned-message retention sweep outcome for [GROUP_ID]. */
    private suspend fun sweep(fixture: NotificationBootstrapTestFixture) {
        val outcome =
            RetentionSweepGroupOutcomeFfi(
                groupIdHex = GROUP_ID,
                status = RetentionSweepStatusFfi.PRUNED,
                prunedMessages = 1uL,
                secretsDeleted = 0uL,
                mediaCiphertextSha256 = emptyList(),
                failureKind = null,
            )
        fixture.appState.applyRetentionSweepOutcomes(ACCOUNT_REF, listOf(outcome), null)
    }

    /** Returns the live notification currently posted for [key], or null if absent. */
    private fun liveCard(key: NotificationDismissalKey): Notification? =
        manager().activeNotifications.firstOrNull { it.tag == key.tag && it.id == key.id }?.notification

    private companion object {
        val MIDDLE_ID = "03".repeat(32)
        const val PRUNED_TEXT = "expired text"
        const val MIDDLE_TEXT = "deleted middle text"
        const val NEWER_TEXT = "unread text"
    }
}
