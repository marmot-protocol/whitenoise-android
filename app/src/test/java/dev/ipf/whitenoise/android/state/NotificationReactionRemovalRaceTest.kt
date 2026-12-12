package dev.ipf.whitenoise.android.state

import android.app.Application
import android.graphics.Color
import android.os.Bundle
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationDismissalKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Reactions cannot restore a removed target's excerpt through a queued initial or correction write (#3323). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ReactionWriteRecordingNotificationManager::class])
class NotificationReactionRemovalRaceTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager = context.notifManager()
    private val reactionKey = LocalNotificationFormatter.reactionDismissalKey(ACCOUNT, GROUP)
    private val messageKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT, GROUP)

    @Before
    fun setUp() {
        context.grantPostNotificationsPermission()
        manager.cancelAll()
        ReactionWriteRecordingNotificationManager.writes.clear()
    }

    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
        ReactionWriteRecordingNotificationManager.writes.clear()
    }

    @Test
    fun localHideFencesAQueuedReactionFirstWrite() = assertRace(localHide = true, lateCorrection = false)

    @Test
    fun acceptedDeletionFencesAQueuedReactionFirstWrite() = assertRace(localHide = false, lateCorrection = false)

    @Test
    fun localHideFencesAQueuedReactionCorrection() = assertRace(localHide = true, lateCorrection = true)

    @Test
    fun acceptedDeletionFencesAQueuedReactionCorrection() = assertRace(localHide = false, lateCorrection = true)

    @Test
    fun acceptedDeletionFencesAnEvictedQueuedReactionFirstWrite() {
        assertRace(localHide = false, lateCorrection = false, evictRemoval = true)
    }

    @Test
    fun acceptedDeletionFencesAnEvictedQueuedReactionCorrection() {
        assertRace(localHide = false, lateCorrection = true, evictRemoval = true)
    }

    @Test
    fun localHideFencesAnEvictedQueuedReactionFirstWrite() {
        assertRace(localHide = true, lateCorrection = false, evictRemoval = true)
    }

    @Test
    fun localHideFencesAnEvictedQueuedReactionCorrection() {
        assertRace(localHide = true, lateCorrection = true, evictRemoval = true)
    }

    @Test
    fun queuedReactionWithoutRemovalStillPostsItsQuote() =
        withQueuedReaction { fixture, probe ->
            fixture.emitUpdate(reaction(fixture.update))
            awaitMainLooperLatch(probe.queued, AWAIT_TIMEOUT_MS)
            probe.release.countDown()
            awaitReactionText(SECRET)
            awaitMainLooperLatch(probe.written, AWAIT_TIMEOUT_MS)
            assertTrue(probe.writes.get() > 0)
        }

    @Test
    fun deletionInAnotherChatStillPostsTheQueuedReactionWithoutItsQuote() =
        withQueuedReaction { fixture, probe ->
            fixture.emitUpdate(reaction(fixture.update))
            awaitMainLooperLatch(probe.queued, AWAIT_TIMEOUT_MS)
            fixture.appState.recordNotificationContentRemoval(RemovedNotificationMessage(ACCOUNT, "other-chat", TARGET))
            probe.removalObserved.set(true)
            probe.release.countDown()
            awaitMainLooperLatch(probe.written, AWAIT_TIMEOUT_MS)
            assertTrue("the reaction itself remains posted", activeReactionText().isNotEmpty())
            assertFalse(activeReactionText().any { SECRET in it })
            assertEquals(0, probe.quotedWritesAfterRemoval.get())
        }

    @Test
    fun quoteFreeRetryDoesNotOutliveItsOriginalDismissalLifetime() =
        withQueuedReaction { fixture, probe ->
            val processing =
                async {
                    fixture.runOnMainLooperPumping {
                        fixture.appState.processNotificationUpdateForTest(reaction(fixture.update))
                    }
                }
            awaitMainLooperLatch(probe.queued, AWAIT_TIMEOUT_MS)
            fixture.appState.recordNotificationContentRemoval(RemovedNotificationMessage(ACCOUNT, "other-chat", TARGET))
            ConversationCardPostSynchronizer.markDismissed(reactionKey.tag, reactionKey.id)
            probe.release.countDown()
            processing.await()
            assertTrue(activeReactionText().isEmpty())
            assertEquals(0, probe.writes.get())
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aRemovalAtTheAvatarWriteNeverRepublishesTheMessage() =
        runBlocking {
            val release = CountDownLatch(1)
            val fetchStarted = CountDownLatch(1)
            val reached = CountDownLatch(1)
            val removed = AtomicBoolean(false)
            val writesAtRemoval = AtomicInteger(-1)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP,
                    messageIdHex = TARGET,
                    isDm = true,
                    previewText = SECRET,
                    emitStartupNotification = false,
                    senderPictureUrl = "https://example.com/quoted-avatar.png",
                    localDisplayName = "Alice",
                    profileImageDownload = { _, _ ->
                        fetchStarted.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        solidColorPng(Color.MAGENTA, sizePx = 4)
                    },
                )
            try {
                AvatarImageLoader.clear()
                fixture.bootstrap()
                fixture.emitUpdate(fixture.update)
                awaitMainLooperLatch(fetchStarted, AWAIT_TIMEOUT_MS)
                assertTrue("the actual recorder saw the initial message card", recordedMessageHasText())
                val probeHook = avatarRemovalProbe(fixture, removed, reached, writesAtRemoval)
                ConversationCardPostSynchronizer.testHook = probeHook
                release.countDown()
                awaitMainLooperLatch(reached, AWAIT_TIMEOUT_MS)
                assertTrue("the removal follows a recorded platform post", writesAtRemoval.get() > 0)
                val staleWrites =
                    ReactionWriteRecordingNotificationManager.writes
                        .drop(writesAtRemoval.get())
                        .filter { it.tag == messageKey.tag && it.id == messageKey.id }
                        .filter { allText(it.notification.extras).any { text -> SECRET in text } }
                assertTrue("actual platform writes must never restore the removed message", staleWrites.isEmpty())
                assertTrue("no cancellation hides a stale rewrite", cardText(messageKey).any { SECRET in it })
            } finally {
                release.countDown()
                fixture.close()
                AvatarImageLoader.clear()
                AvatarImageLoader.resetProfileImageFetcherForTests()
            }
        }

    private fun withQueuedReaction(
        lateCorrection: Boolean = false,
        block: suspend CoroutineScope.(NotificationBootstrapTestFixture, ReactionWriteProbe) -> Unit,
    ) = runBlocking {
        val fixture = fixture(CountDownLatch(0))
        val probe = ReactionWriteProbe(lateCorrection = lateCorrection)
        try {
            fixture.bootstrap()
            ConversationCardPostSynchronizer.testHook = probe.hook
            block(fixture, probe)
        } finally {
            probe.release.countDown()
            fixture.close()
        }
    }

    private fun recordedMessageHasText(): Boolean =
        ReactionWriteRecordingNotificationManager.writes.any {
            it.tag == messageKey.tag &&
                it.id == messageKey.id &&
                allText(it.notification.extras).any { text -> SECRET in text }
        }

    private fun cardText(key: NotificationDismissalKey): List<String> =
        manager
            .activeCardFor(key.tag, key.id)
            ?.extras
            ?.let(::allText)
            .orEmpty()

    private fun avatarRemovalProbe(
        fixture: NotificationBootstrapTestFixture,
        removed: AtomicBoolean,
        reached: CountDownLatch,
        writesAtRemoval: AtomicInteger,
    ) = run {
        val removalThread = AtomicReference<Thread?>(null)
        conversationCardHook(
            onBarrier = { _, barrier, tag, id ->
                val atTargetWrite = tag == messageKey.tag && id == messageKey.id
                if (
                    atTargetWrite &&
                    barrier == ConversationCardBarrier.BEFORE_PLATFORM_WRITE &&
                    removed.compareAndSet(false, true)
                ) {
                    writesAtRemoval.set(ReactionWriteRecordingNotificationManager.writes.size)
                    fixture.appState.recordNotificationContentRemoval(
                        RemovedNotificationMessage(ACCOUNT, GROUP, TARGET),
                    )
                    removalThread.set(Thread.currentThread())
                }
            },
            onLockReleased = { _, tag, id ->
                if (tag == messageKey.tag && id == messageKey.id && removalThread.get() === Thread.currentThread()) {
                    reached.countDown()
                }
            },
        )
    }

    private fun assertRace(
        localHide: Boolean,
        lateCorrection: Boolean,
        evictRemoval: Boolean = false,
    ) = runBlocking {
        val identityReady = CountDownLatch(if (lateCorrection) 1 else 0)
        val fixture = fixture(identityReady, lateCorrection)
        val probe = ReactionWriteProbe(lateCorrection)
        try {
            fixture.bootstrap()
            fixture.awaitRuntimeEventSubscription()
            ConversationCardPostSynchronizer.testHook = probe.hook
            fixture.emitUpdate(reaction(fixture.update))
            if (lateCorrection) {
                awaitReactionText(SECRET)
                identityReady.countDown()
            }
            awaitMainLooperLatch(probe.queued, AWAIT_TIMEOUT_MS)
            probe.removalRequested.set(true)
            val hide =
                if (localHide) {
                    async {
                        fixture.runOnMainLooperPumping { fixture.appState.hideMessageForMe(ACCOUNT, GROUP, TARGET) }
                    }
                } else {
                    fixture.emitRuntimeEvent(deletion())
                    null
                }
            awaitMainLooperLatch(probe.removalWaiting, AWAIT_TIMEOUT_MS)
            probe.removalObserved.set(true)
            if (evictRemoval) evictTargetRemoval(fixture)
            probe.release.countDown()
            hide?.let { assertTrue(it.await()) }
            awaitMainLooperLatch(probe.removalCompleted, AWAIT_TIMEOUT_MS)
            if (evictRemoval) assertOtherScopeControls(fixture) else assertScopeControls(fixture)
            assertEquals("no queued reaction quote may land after the removal", 0, probe.quotedWritesAfterRemoval.get())
            assertFalse(manager.activeNotifications.flatMap { allText(it.notification.extras) }.any { SECRET in it })
        } finally {
            identityReady.countDown()
            probe.release.countDown()
            fixture.close()
        }
    }

    private fun evictTargetRemoval(fixture: NotificationBootstrapTestFixture) {
        repeat(513) { index ->
            fixture.appState.recordNotificationContentRemoval(
                RemovedNotificationMessage(ACCOUNT, "ee00${index.toString(16).padStart(4, '0')}", TARGET),
            )
        }
    }

    private suspend fun assertScopeControls(fixture: NotificationBootstrapTestFixture) {
        fixture.emitUpdate(
            reaction(fixture.update).copy(messageIdHex = FRESH_REACTION, notificationKey = "reaction:$FRESH_REACTION"),
        )
        awaitReactionText("👍", expectedMessageId = FRESH_REACTION)
        assertFalse(activeReactionText().any { SECRET in it })
        assertOtherScopeControls(fixture)
    }

    private suspend fun assertOtherScopeControls(fixture: NotificationBootstrapTestFixture) {
        val otherGroup =
            reaction(fixture.update).copy(
                groupIdHex = OTHER_GROUP,
                notificationKey = "reaction:$OTHER_GROUP",
                reactedToPreview = "other group quote",
            )
        val otherAccount =
            reaction(fixture.update).copy(
                accountRef = OTHER_ACCOUNT,
                accountIdHex = OTHER_ACCOUNT,
                notificationKey = "reaction:$OTHER_ACCOUNT",
                reactedToPreview = "other account quote",
            )
        fixture.runOnMainLooperPumping {
            fixture.appState.processNotificationUpdateForTest(otherGroup)
            fixture.appState.processNotificationUpdateForTest(otherAccount)
        }
        val payloadText = manager.activeNotifications.flatMap { allText(it.notification.extras) }
        assertTrue(payloadText.any { "other group quote" in it })
        assertTrue(payloadText.any { "other account quote" in it })
    }

    private fun fixture(
        identityReady: CountDownLatch,
        lateCorrection: Boolean = false,
    ) = NotificationBootstrapTestFixture(
        context = context,
        groupIdHex = GROUP,
        messageIdHex = TARGET,
        emitStartupNotification = false,
        notificationUsersHaveDisplayNames = false,
        localDisplayName = if (lateCorrection) null else "Alice",
        onDisplayName = { _, _ ->
            check(identityReady.await(5, TimeUnit.SECONDS))
            "Alice"
        },
    )

    private fun reaction(update: NotificationUpdateFfi) =
        update.copy(
            messageIdHex = REACTION,
            notificationKey = "reaction:$REACTION",
            reactionEmoji = "👍",
            reactedToPreview = SECRET,
        )

    private fun deletion() =
        timelineProjectionEvent(
            accountLabel = ACCOUNT,
            groupIdHex = GROUP,
            changes =
                listOf(
                    TimelineMessageChangeFfi.Upsert(
                        TimelineUpdateTriggerFfi.MESSAGE_DELETED,
                        projectedRecord(TARGET, 12uL, deleted = true),
                    ),
                ),
            chatListTrigger = ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED,
        )

    private suspend fun awaitReactionText(
        text: String,
        expectedMessageId: String? = null,
    ) = awaitMainLooper(AWAIT_TIMEOUT_MS) {
        val card = manager.activeCardFor(reactionKey.tag, reactionKey.id)
        val messageId = card?.extras?.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX)
        (expectedMessageId == null || messageId == expectedMessageId) &&
            card
                ?.extras
                ?.let(::allText)
                .orEmpty()
                .any { text in it }
    }

    private fun activeReactionText(): List<String> = cardText(reactionKey)

    private fun allText(bundle: Bundle): List<String> =
        bundle.keySet().flatMap { key ->
            @Suppress("DEPRECATION")
            when (val value = bundle.get(key)) {
                is CharSequence -> listOf(value.toString())
                is Bundle -> allText(value)
                is Array<*> ->
                    value.flatMap {
                        when (it) {
                            is Bundle -> allText(it)
                            is CharSequence -> listOf(it.toString())
                            else -> emptyList()
                        }
                    }
                else -> emptyList()
            }
        }

    private inner class ReactionWriteProbe(
        private val lateCorrection: Boolean,
    ) {
        val queued = CountDownLatch(1)
        val release = CountDownLatch(1)
        val removalWaiting = CountDownLatch(1)
        val removalCompleted = CountDownLatch(1)
        val written = CountDownLatch(1)
        val removalRequested = AtomicBoolean(false)
        val removalObserved = AtomicBoolean(false)
        val writes = AtomicInteger(0)
        val quotedWritesAfterRemoval = AtomicInteger(0)
        private val attempts = AtomicInteger(0)

        private fun isReactionCard(
            tag: String,
            id: Int,
        ) = tag == reactionKey.tag && id == reactionKey.id

        val hook =
            conversationCardHook(
                onAwaitingLock = { op, tag, id ->
                    val scope = LocalNotificationFormatter.conversationScopeOfCard(tag, id)
                    val isRemoval = op == ConversationCardOp.DISMISS_CANCEL && scope == (ACCOUNT to GROUP)
                    if (removalRequested.get() && isRemoval) removalWaiting.countDown()
                },
                onLockReleased = { op, tag, id ->
                    if (removalRequested.get() && op == ConversationCardOp.DISMISS_CANCEL && isReactionCard(tag, id)) {
                        removalCompleted.countDown()
                    }
                },
                onBarrier = { op, barrier, tag, id ->
                    if (op == ConversationCardOp.SHOW_NOTIFY && isReactionCard(tag, id)) {
                        val heldAttempt = if (lateCorrection) 2 else 1
                        if (
                            barrier == ConversationCardBarrier.BEFORE_PLATFORM_WRITE &&
                            attempts.incrementAndGet() == heldAttempt
                        ) {
                            queued.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        if (barrier == ConversationCardBarrier.AFTER_WRITE) {
                            writes.incrementAndGet()
                            if (removalObserved.get() && activeReactionText().any { SECRET in it }) {
                                quotedWritesAfterRemoval.incrementAndGet()
                            }
                            written.countDown()
                        }
                    }
                },
            )
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val OTHER_ACCOUNT = "account-b"
        const val GROUP = "ab12cd34"
        const val OTHER_GROUP = "ab12cd3456"
        val TARGET = "ab".repeat(32)
        val REACTION = "cd".repeat(32)
        val FRESH_REACTION = "ef".repeat(32)
        const val SECRET = "removed quoted secret"
        const val AWAIT_TIMEOUT_MS = 10_000L
    }
}
