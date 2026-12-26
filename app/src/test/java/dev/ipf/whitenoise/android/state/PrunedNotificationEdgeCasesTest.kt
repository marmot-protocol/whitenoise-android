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
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import dev.ipf.whitenoise.android.notifications.NotificationPostPacer
import dev.ipf.whitenoise.android.notifications.NotificationPreviewMode
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Covers delayed tray updates, targeted card fallback, cross-group media eviction order, and concurrent inserts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
internal class PrunedNotificationEdgeCasesTest : NotificationCandidateRetryTestBase() {
    /** A delayed tray catch-up after restart keeps the surviving unread notification and never restores pruned text. */
    @Test
    fun aDelayedRewriteCatchUpAfterRestartKeepsSurvivingUnreadNotification() =
        withStoredRows { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            restartProcess()
            val staleSnapshot = manager().activeNotifications
            val written = AtomicBoolean(false)
            val readsAfterWrite = AtomicInteger(0)
            usePresenter(
                fixture,
                LocalNotificationPresenter(
                    context,
                    activeNotificationsProvider = { nm ->
                        if (written.get() && readsAfterWrite.incrementAndGet() > 1) {
                            nm.activeNotifications
                        } else {
                            staleSnapshot
                        }
                    },
                    notificationPoster = { compat, tag, id, notification ->
                        compat.notify(tag, id, notification)
                        written.set(true)
                    },
                ),
            )
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertTrue("first tray confirmation must observe the stale snapshot", readsAfterWrite.get() >= 2)
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
        }

    /** A failed mention rewrite cancels only the mention card and leaves a verified normal message card untouched. */
    @Test
    fun aFailedMentionRewriteCancelsOnlyTheMentionCardAndKeepsTheNormalCard() =
        withStoredRows { fixture ->
            val mentionNewerId = "03".repeat(32)
            val mentionKey = LocalNotificationFormatter.mentionDismissalKey(ACCOUNT_REF, GROUP_ID)
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val normalBefore = requireNotNull(liveCard(cardKey))
            show(fixture.message(OLDER_ID, PRUNED_TEXT).copy(isMention = true))
            show(fixture.message(mentionNewerId, OLDER_TEXT).copy(isMention = true))
            usePresenter(
                fixture,
                LocalNotificationPresenter(
                    context,
                    notificationPoster = { compat, tag, id, notification ->
                        if (id != LocalNotificationFormatter.MENTION_NOTIFICATION_ID) {
                            compat.notify(tag, id, notification)
                        }
                    },
                ),
            )
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(mentionNewerId, 13uL)))
            sweep(fixture)
            assertNull("failed mention card must be cancelled", liveCard(mentionKey))
            val normalAfter = requireNotNull(liveCard(cardKey))
            assertEquals(revision(normalBefore), revision(normalAfter))
            assertEquals(listOf(NEWER_TEXT), cardMessages())
        }

    /** Media eviction finishes for every pruned group before the first group's notification pass runs. */
    @Test
    fun mediaEvictionForAllPrunedGroupsRunsBeforeFirstNotificationPassCompletes() {
        val secondGroupId = "22".repeat(32)
        val firstMediaKey = mediaCacheKey(ACCOUNT_REF, GROUP_ID, OLDER_ID, 0)
        val secondMediaKey = mediaCacheKey(ACCOUNT_REF, secondGroupId, MESSAGE_ID, 0)
        val secondTag = "cd".repeat(32)
        val secondMediaAlreadyGone = AtomicBoolean(false)
        val target = AtomicReference<NotificationBootstrapTestFixture?>()
        withFixture(
            onTimelineQuery = { _, query ->
                target.get()?.let { fx ->
                    if (fx.appState.diskMediaCache.getIfSmall(secondMediaKey) == null) {
                        secondMediaAlreadyGone.set(true)
                    }
                }
                steppedPage(query, timeline.get())
            },
        ) { fixture ->
            fixture.appState.cacheMediaPlaintext(firstMediaKey, byteArrayOf(1, 2, 3))
            fixture.appState.diskMediaCache.put(
                secondMediaKey,
                byteArrayOf(4, 5, 6),
                fixture.appState.diskMediaCache.capturePublicationToken(),
                ciphertextTag = secondTag,
            )
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            timeline.set(listOf(record(OLDER_ID, 11uL)))
            target.set(fixture)
            val outcomes =
                listOf(
                    RetentionSweepGroupOutcomeFfi(
                        groupIdHex = GROUP_ID,
                        status = RetentionSweepStatusFfi.PRUNED,
                        prunedMessages = 1uL,
                        secretsDeleted = 0uL,
                        mediaCiphertextSha256 = listOf("ab".repeat(32)),
                        failureKind = null,
                    ),
                    RetentionSweepGroupOutcomeFfi(
                        groupIdHex = secondGroupId,
                        status = RetentionSweepStatusFfi.PRUNED,
                        prunedMessages = 1uL,
                        secretsDeleted = 0uL,
                        mediaCiphertextSha256 = listOf(secondTag),
                        failureKind = null,
                    ),
                )
            fixture.appState.applyRetentionSweepOutcomes(ACCOUNT_REF, outcomes, null)
            assertTrue(
                "second group's decrypted media must already be evicted before first group's notification lookups run",
                secondMediaAlreadyGone.get(),
            )
            assertNull(fixture.appState.cachedMediaPlaintext(firstMediaKey))
            assertNull(fixture.appState.diskMediaCache.getIfSmall(secondMediaKey))
        }
    }

    /** A concurrent insert between neighbor cursor queries retries instead of dropping a stored unread message. */
    @Test
    fun aConcurrentInsertBetweenNeighborReadsDoesNotDropAStoredMessage() {
        val predecessorId = "01".repeat(32)
        val insertedId = "02".repeat(32)
        val injected = AtomicBoolean(false)
        withFixture(
            onTimelineQuery = { _, query ->
                if (query.afterMessageId == predecessorId && injected.compareAndSet(false, true)) {
                    timeline.set(
                        listOf(
                            record(predecessorId, 10uL),
                            record(insertedId, 11uL),
                            record(MESSAGE_ID, 12uL),
                        ),
                    )
                }
                steppedPage(query, timeline.get())
            },
        ) { fixture ->
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            timeline.set(listOf(record(predecessorId, 10uL), record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertTrue("concurrent insert must have shifted the first neighbor read", injected.get())
            assertEquals(listOf(NEWER_TEXT), cardMessages())
            assertPrunedTextGone()
        }
    }

    /** A clean replacement posted after the final failed rewrite is spared by targeted fallback under the card lock. */
    @Test
    fun aCleanReplacementAfterFinalFailedRewriteIsSparedByFallback() =
        withStoredRows { fixture ->
            val freshId = "04".repeat(32)
            val freshText = "clean replacement unread"
            show(fixture.message(freshId, freshText))
            val cleanReplacement = requireNotNull(liveCard(cardKey)).clone()
            manager().cancel(cardKey.tag, cardKey.id)
            ConversationCardPostedRegistry.clearPosted(cardKey.tag, cardKey.id)

            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val rewriteAttempts = AtomicInteger(0)
            val replaced = AtomicBoolean(false)
            usePresenter(
                fixture,
                LocalNotificationPresenter(
                    context,
                    notificationPoster = { compat, tag, id, _ ->
                        if (rewriteAttempts.incrementAndGet() >= 3 && replaced.compareAndSet(false, true)) {
                            // Silently shed the third rewrite, then land a brand-new clean card before fallback runs.
                            LocalNotificationPresenter(context)
                                .publisher
                                .postNotificationSafely(compat, tag, id, cleanReplacement)
                        }
                    },
                ),
            )
            timeline.set(listOf(record(MESSAGE_ID, 12uL), record(freshId, 13uL)))
            sweep(fixture)
            assertTrue("clean replacement must have landed after final failed rewrite", replaced.get())
            assertEquals(listOf(freshText), cardMessages())
            assertPrunedTextGone()
        }

    /** A busy mention card exhausting the 6-pass budget cancels only the mention card and keeps a verified sibling. */
    @Test
    fun anUnresolvedMentionCardExhaustingPassBudgetKeepsVerifiedNormalCard() {
        val mentionKey = LocalNotificationFormatter.mentionDismissalKey(ACCOUNT_REF, GROUP_ID)
        val mentionIds = List(8) { index -> "%02x".format(index + 0x40).repeat(32) }
        val pass = AtomicInteger(0)
        withFixture(
            onTimelineQuery = { _, query ->
                if (query.beforeMessageId != null && query.beforeMessageId != MESSAGE_ID) {
                    error("transient mention read failure")
                }
                steppedPage(query, timeline.get())
            },
        ) { fixture ->
            val prebuiltMentions =
                mentionIds.mapIndexed { idx, id ->
                    show(fixture.message(id, "mention-$idx").copy(isMention = true))
                    val card = requireNotNull(liveCard(mentionKey)).clone()
                    manager().cancel(mentionKey.tag, mentionKey.id)
                    ConversationCardPostedRegistry.clearPosted(mentionKey.tag, mentionKey.id)
                    card
                }
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            val normalBefore = requireNotNull(liveCard(cardKey))
            show(fixture.message(mentionIds[0], PRUNED_TEXT).copy(isMention = true))
            val compat = NotificationManagerCompat.from(context)
            val publisher = LocalNotificationPresenter(context).publisher
            val activeProvider = { nm: android.app.NotificationManager ->
                val step = pass.incrementAndGet()
                if (step in 2..6) {
                    publisher.postNotificationSafely(compat, mentionKey.tag, mentionKey.id, prebuiltMentions[step - 1])
                }
                nm.activeNotifications
            }
            usePresenter(fixture, LocalNotificationPresenter(context, activeNotificationsProvider = activeProvider))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            sweep(fixture)
            assertNull("unresolved mention card must be cancelled after exhausting pass budget", liveCard(mentionKey))
            val normalAfter = requireNotNull(liveCard(cardKey))
            assertEquals(revision(normalBefore), revision(normalAfter))
            assertEquals(listOf(NEWER_TEXT), cardMessages())
        }
    }

    /** Continuous unpaced writes cannot stall a sweep from cancelling expired cards and advancing to the next group. */
    @Test
    fun pacingStarvationStillCancelsExpiredCardAndAdvancesToNextGroup() =
        withStoredRows { fixture ->
            val secondGroupId = "22".repeat(32)
            val secondKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, secondGroupId)
            val clock = AtomicLong(1_000L)
            val draining =
                NotificationPostPacer(
                    refillIntervalMillis = 10_000L,
                    burstCapacity = 1,
                    nowMillis = clock::get,
                    sleep = { millis -> clock.addAndGet(millis) },
                )
            repeat(5) { draining.recordUnpaced() }
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            show(fixture.message(MESSAGE_ID, NEWER_TEXT))
            show(fixture.message(OLDER_ID, PRUNED_TEXT).copy(groupIdHex = secondGroupId))
            usePresenter(fixture, LocalNotificationPresenter(context, postPacer = draining))
            timeline.set(listOf(record(MESSAGE_ID, 12uL)))
            val outcomes =
                listOf(
                    RetentionSweepGroupOutcomeFfi(
                        GROUP_ID,
                        RetentionSweepStatusFfi.PRUNED,
                        1uL,
                        0uL,
                        emptyList(),
                        null,
                    ),
                    RetentionSweepGroupOutcomeFfi(
                        secondGroupId,
                        RetentionSweepStatusFfi.PRUNED,
                        1uL,
                        0uL,
                        emptyList(),
                        null,
                    ),
                )
            fixture.appState.applyRetentionSweepOutcomes(ACCOUNT_REF, outcomes, null)
            assertNull("starved rewrite falls back and cancels expired card", liveCard(cardKey))
            assertNull("second group's expired-only card cancels without waiting on pacing", liveCard(secondKey))
        }

    /** When preview redaction turns a mixed card into a stamped hidden card, a concurrent sweep retains it safely. */
    @Test
    fun inFlightRedactedCardRetainsSafeHiddenPayloadAcrossSweep() =
        withStoredRows { fixture ->
            // Seed a legacy unstamped entry on screen so the pre-redaction MessagingStyle carries an unstamped item.
            show(fixture.message(OLDER_ID, PRUNED_TEXT))
            val legacyCard = requireNotNull(liveCard(cardKey)).clone()
            val messages = legacyCard.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            messages?.filterIsInstance<android.os.Bundle>()?.forEach { bundle ->
                bundle.getBundle("extras")?.remove("wn_message_id")
            }
            manager().notify(cardKey.tag, cardKey.id, legacyCard)

            val reachedWrite = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            ConversationCardPostSynchronizer.testHook =
                object : ConversationCardTestHook {
                    override fun onBarrier(
                        op: ConversationCardOp,
                        barrier: ConversationCardBarrier,
                        notificationTag: String,
                        notificationId: Int,
                    ) {
                        if (op == ConversationCardOp.SHOW_NOTIFY &&
                            barrier == ConversationCardBarrier.BEFORE_PLATFORM_WRITE
                        ) {
                            kotlinx.coroutines.runBlocking {
                                NotificationPreviewPreferences.setMode(
                                    context,
                                    NotificationPreviewMode.NONE,
                                    scrub = { true },
                                )
                            }
                        } else if (op == ConversationCardOp.SHOW_NOTIFY &&
                            barrier == ConversationCardBarrier.AFTER_WRITE
                        ) {
                            reachedWrite.complete(Unit)
                            kotlinx.coroutines.runBlocking { releaseWrite.await() }
                        }
                    }
                }
            try {
                val showJob =
                    kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.DEFAULT) {
                        LocalNotificationPresenter(context)
                            .show(fixture.message(MESSAGE_ID, NEWER_TEXT), redactContent = false) { "sender" }
                    }
                reachedWrite.await()
                val capture =
                    requireNotNull(
                        fixture.appState.localNotificationPresenter.retirement
                            .captureConversationDismissal(ACCOUNT_REF, GROUP_ID, endsWaits = false),
                    )
                releaseWrite.complete(Unit)
                assertTrue("stamped redacted card must survive the concurrent sweep", showJob.await())
                assertNotNull(liveCard(cardKey))
                assertTrue(capture.cutoffMs > 0L)
            } finally {
                ConversationCardPostSynchronizer.testHook = null
                NotificationPreviewPreferences.setMode(
                    context,
                    NotificationPreviewMode.FULL,
                    scrub = { true },
                )
            }
        }

    private fun withStoredRows(block: suspend (NotificationBootstrapTestFixture) -> Unit) =
        withFixture(onTimelineQuery = { _, query -> steppedPage(query, timeline.get()) }, block = block)

    private fun usePresenter(
        fixture: NotificationBootstrapTestFixture,
        presenter: LocalNotificationPresenter,
    ) = WhiteNoiseAppState::class.java
        .getDeclaredField("localNotificationPresenter")
        .apply { isAccessible = true }
        .set(fixture.appState, presenter)

    private suspend fun show(update: NotificationUpdateFfi) =
        assertTrue(LocalNotificationPresenter(context).show(update, redactContent = false, shortNpub = { "sender" }))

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

    private fun restartProcess() {
        val card = requireNotNull(liveCard(cardKey)).clone()
        card.extras.putString(EXTRA_PAYLOAD_REVISION, "earlier-process:1")
        manager().notify(cardKey.tag, cardKey.id, card)
        ConversationCardPostedRegistry.resetForTests()
    }

    private fun liveCard(key: NotificationDismissalKey): Notification? =
        manager().activeNotifications.firstOrNull { it.tag == key.tag && it.id == key.id }?.notification

    private fun revision(card: Notification?): String? = requireNotNull(card).extras.getString(EXTRA_PAYLOAD_REVISION)

    private fun assertPrunedTextGone() = assertFalse(activeCardText().orEmpty().contains(PRUNED_TEXT))

    private companion object {
        const val PRUNED_TEXT = "expired text"
        const val OLDER_TEXT = "older unread text"
        const val NEWER_TEXT = "unread text"
    }
}
