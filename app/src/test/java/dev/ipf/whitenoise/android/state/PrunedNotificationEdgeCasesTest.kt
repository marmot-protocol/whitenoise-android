package dev.ipf.whitenoise.android.state

import android.app.Notification
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.EXTRA_PAYLOAD_REVISION
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
