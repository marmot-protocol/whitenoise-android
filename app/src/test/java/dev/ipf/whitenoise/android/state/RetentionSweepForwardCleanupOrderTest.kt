package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepReportFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.playbackPlaintextFileName
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationGroupChild
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): the retention sweep's saved-forward cleanup waits on
 * the forward store, so an open chat applies its prune first. A busy store never holds back the pruned message's card
 * dismissal or the eviction of its decrypted copy, and a chat closed during its sweep still gets the cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class RetentionSweepForwardCleanupOrderTest {
    private val context: Context by lazy { ApplicationProvider.getApplicationContext() }
    private val card =
        LocalNotificationFormatter.conversationDismissalKey(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
        )

    /**
     * With the forward store held, an open chat's sweep still dismisses the pruned message's card and evicts its
     * playback copy, and the forward cleanup then waits for the store.
     */
    @Test
    fun anOpenChatsPruneIsAppliedWhileTheForwardStoreIsBusy() =
        runBlocking {
            val sweeps = AtomicInteger(0)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val storeLane = HoldableStoreLane()
            val store = CountingEmptyStore()
            val scripted = expiringVoiceNoteSubscriptions()
            val appState =
                conversationTimelineTestAppState(
                    scripted.subscriptions,
                    marmotRuntime = AppMarmotRuntime("test", sweepingMarmot(sweeps, nowMillis)),
                    marmotIoDispatcher = io,
                )
            val forwardStore = SerializedPendingForwardRequestStore(store, storeLane.dispatcher)
            appState.forwardRequestPersistence.override(forwardStore)
            val controller = openChat(appState, nowMillis)
            val notifications = context.getSystemService(NotificationManager::class.java)
            val prunedCopy = playbackCopy()
            try {
                // The first sweep finds nothing expired, and its forward cleanup reads the store once.
                awaitConversationCondition {
                    controller.timeline.size == 1 && sweeps.get() == 1 && store.loads.get() == 1
                }
                pumpMainLooper(steps = 10)
                postConversationCard(notifications)
                storeLane.hold()
                nowMillis.set(NOW_MILLIS + 5_000L)
                controller.signalForegroundSweepScheduleChanged()
                val applied =
                    runCatching {
                        awaitConversationCondition {
                            sweeps.get() == 2 &&
                                !prunedCopy.exists() &&
                                (card.tag to card.id) !in notifications.activeNotifications.map { it.tag to it.id }
                        }
                    }.isSuccess
                assertTrue("the open chat's prune must be applied while the forward store is busy", applied)
                awaitConversationCondition { storeLane.hasParkedTask }
                assertTrue("the forward cleanup is still waiting for the store", storeLane.isHeld)
            } finally {
                storeLane.release()
                prunedCopy.delete()
                ConversationCardPostedRegistry.clearPosted(card.tag, card.id)
                notifications.cancelAll()
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
                storeLane.close()
            }
        }

    /**
     * The chat closes while MDK's report for its admitted sweep is still on its way. Once the report lands, the saved
     * forward whose source deadline has passed is still cleared, though the closed chat runs no further sweep.
     */
    @Test
    fun aChatClosedDuringItsSweepStillClearsTheExpiredForward() =
        runBlocking {
            val sweeps = AtomicInteger(0)
            val report = CountDownLatch(1)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val scripted = expiringVoiceNoteSubscriptions()
            val marmot = sweepingMarmot(sweeps, nowMillis, secondReport = report)
            val appState =
                conversationTimelineTestAppState(
                    scripted.subscriptions,
                    marmotRuntime = AppMarmotRuntime("test", marmot),
                    marmotIoDispatcher = io,
                )
            val backing = ForwardTestPendingStore()
            val loads = AtomicInteger(0)
            val store =
                object : PendingForwardRequestStore by backing {
                    override fun load(): PendingForwardRequest? {
                        loads.incrementAndGet()
                        return backing.load()
                    }
                }
            appState.forwardRequestPersistence.override(SerializedPendingForwardRequestStore(store))
            val controller = openChat(appState, nowMillis)
            try {
                backing.save(forwardExpiringAt(controller, deadlineSeconds = NOW_MILLIS / 1_000L + 2L))
                awaitConversationCondition {
                    controller.timeline.size == 1 && sweeps.get() == 1 && loads.get() >= 1
                }
                pumpMainLooper(steps = 10)
                nowMillis.set(NOW_MILLIS + 5_000L)
                awaitConversationCondition {
                    if (sweeps.get() < 2) controller.signalForegroundSweepScheduleChanged()
                    sweeps.get() == 2
                }
                controller.onCleared()
                report.countDown()
                val cleared = runCatching { awaitConversationCondition { backing.current == null } }.isSuccess
                assertTrue("a chat closed during its sweep must still clear the expired forward", cleared)
            } finally {
                report.countDown()
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
            }
        }

    /** A saved text forward from [controller]'s chat whose source disappears at [deadlineSeconds]. */
    private fun forwardExpiringAt(
        controller: ConversationController,
        deadlineSeconds: Long,
    ): PendingForwardRequest {
        val groupId = controller.group.groupIdHex
        val payload = ForwardMessagePayload.Text(groupId, EXPIRED_TEXT, "words", deadlineSeconds.toULong())
        val account = requireNotNull(controller.boundAccountRef)
        return PendingForwardRequest("expired", account, groupId, listOf(payload), account, listOf("dest-a"))
    }

    /** Opens the test chat on [appState], reading time from [nowMillis], with its foreground sweep running. */
    private fun openChat(
        appState: WhiteNoiseAppState,
        nowMillis: AtomicLong,
    ) = ConversationController(
        appState = appState,
        initialGroup = conversationTimelineTestGroup(),
        initialMemberSnapshot = conversationTimelineMemberSnapshot(),
        groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        clockMillis = nowMillis::get,
        startOnConstruction = true,
    )

    /** Runs the paused main looper [steps] times, with a short pause for background work between runs. */
    private fun pumpMainLooper(steps: Int) {
        repeat(steps) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
    }

    /**
     * Counts retention sweeps, and prunes the test row once [nowMillis] passes its deadline. When [secondReport] is
     * given, the second sweep's report waits for it.
     */
    private fun sweepingMarmot(
        sweeps: AtomicInteger,
        nowMillis: AtomicLong,
        secondReport: CountDownLatch? = null,
    ): MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            proxy,
            method,
            arguments,
            ->
            when {
                method.name.startsWith("sweepExpiredRetention") -> {
                    if (sweeps.incrementAndGet() == 2) secondReport?.await(10, TimeUnit.SECONDS)
                    val pruned = nowMillis.get() >= NOW_MILLIS + 1_000L
                    RetentionSweepReportFfi(groups = listOf(sweepOutcome(pruned)))
                }
                method.name == "toString" -> "ForwardCleanupSweepingMarmot"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    /** The test group's sweep outcome: its one voice note pruned when [pruned], otherwise nothing expired yet. */
    private fun sweepOutcome(pruned: Boolean) =
        RetentionSweepGroupOutcomeFfi(
            groupIdHex = ConversationTimelineTestIds.GROUP_ID,
            status = if (pruned) RetentionSweepStatusFfi.PRUNED else RetentionSweepStatusFfi.NO_EXPIRED_MESSAGES,
            prunedMessages = if (pruned) 1uL else 0uL,
            secretsDeleted = 0uL,
            mediaCiphertextSha256 = if (pruned) listOf(HASH) else emptyList(),
            failureKind = null,
        )

    /** One sent voice note that expires a second after [NOW_MILLIS], with the attachment hashed [HASH]. */
    private fun expiringVoiceNoteSubscriptions(): ScriptedConversationLiveSubscriptions {
        val record =
            timelineRecord(messageId = EXPIRED, timelineAt = 1uL).copy(
                direction = "sent",
                retentionExpiresAt = (NOW_MILLIS / 1_000L).toULong() + 1uL,
                media = MessageAttachments.acceptedOutcomes(listOf(reference())),
            )
        val page = TimelinePageFfi(messages = listOf(record), hasMoreBefore = false, hasMoreAfter = false)
        return ScriptedConversationLiveSubscriptions(
            timelineScripts = listOf(ScriptedConversationTimelineSubscription(page)),
            group = conversationTimelineTestGroup(),
        )
    }

    /** Posts the chat's conversation card, as a message that arrived before the sweep would have. */
    private fun postConversationCard(notifications: NotificationManager) {
        notifications.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val child = NotificationGroupChild(card.tag, card.id, UUID.randomUUID().toString())
        val builder = NotificationCompat.Builder(context, TEST_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
        val notification = UserEventNotificationGroup.decorateChild(context, builder, child, silent = true).build()
        ConversationCardPostSynchronizer.withLock(card.tag, card.id, ConversationCardOp.SHOW_NOTIFY) {
            synchronized(UserEventNotificationGroup.mutationLock) {
                notifications.notify(card.tag, card.id, notification)
            }
        }
    }

    /** Creates the voice note's decrypted playback copy after the process-startup playback sweep has settled. */
    private fun playbackCopy(): File {
        runBlocking { (context.applicationContext as? WhiteNoiseApplication)?.awaitStartupPlaybackSweepForTests() }
        val name = playbackPlaintextFileName(EXPIRED, 0, 1uL, "m4a", HASH)
        return File(File(context.cacheDir, MediaCacheDirs.VOICE), name).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
    }

    /** The voice note's encrypted attachment reference, hashed [HASH]. */
    private fun reference() =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = HASH,
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "clip.m4a",
            mediaType = "audio/mp4",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )

    private companion object {
        const val EXPIRED = "e1e1"
        val EXPIRED_TEXT = "e2".repeat(32)
        val HASH = "aa".repeat(32)
        const val NOW_MILLIS = 1_700_000_000_000L
        const val TEST_CHANNEL = "forward-cleanup-test"
    }
}

/** An empty forward store that counts its reads, each of which is one store-lane task such as a sweep's cleanup. */
private class CountingEmptyStore : PendingForwardRequestStore {
    val loads = AtomicInteger(0)

    /** Keeps nothing. */
    override fun save(request: PendingForwardRequest): Boolean = false

    /** Counts the read and finds no saved forward. */
    override fun load(): PendingForwardRequest? = null.also { loads.incrementAndGet() }

    /** Has nothing to remove. */
    override fun remove(requestId: String) = Unit

    /** Has nothing to clear. */
    override fun clear() = Unit
}

/** A one-thread forward-store lane that, once [hold] is called, parks each later task until [release]. */
private class HoldableStoreLane : AutoCloseable {
    private val thread = Executors.newSingleThreadExecutor()
    private val held = AtomicBoolean(false)
    private val parked = CountDownLatch(1)
    private val released = CountDownLatch(1)

    /** The lane, as the forward store's dispatcher. */
    val dispatcher =
        Executor { task ->
            thread.execute {
                if (held.get()) {
                    parked.countDown()
                    released.await(10, TimeUnit.SECONDS)
                }
                task.run()
            }
        }.asCoroutineDispatcher()

    /** True once a task waits on the held lane. */
    val hasParkedTask: Boolean get() = parked.count == 0L

    /** True until [release]. */
    val isHeld: Boolean get() = released.count == 1L

    /** Parks every task that reaches the lane from now on. */
    fun hold() = held.set(true)

    /** Lets parked and later tasks run. */
    fun release() = released.countDown()

    /** Releases the lane and stops its thread, once nothing waits on it any more. */
    override fun close() {
        release()
        thread.shutdownNow()
    }
}
