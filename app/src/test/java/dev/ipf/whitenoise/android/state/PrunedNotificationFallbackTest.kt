package dev.ipf.whitenoise.android.state

import android.app.Notification
import androidx.core.app.NotificationManagerCompat
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
            try {
                val write =
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.DEFAULT) {
                        LocalNotificationPresenter(context)
                            .show(fixture.message(OLDER_ID, PRUNED_TEXT), redactContent = false) { "sender" }
                    }
                enteredWrite.await()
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
        const val PRUNED_TEXT = "expired text"
        const val NEWER_TEXT = "unread text"
    }
}
