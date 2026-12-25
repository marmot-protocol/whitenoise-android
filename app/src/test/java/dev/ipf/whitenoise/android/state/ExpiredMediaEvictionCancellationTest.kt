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
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.playbackPlaintextFileName
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.ConversationCardScope
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationGroupChild
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystem
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Expiry eviction runs through the playback purge even when the sweep that started it is cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class ExpiredMediaEvictionCancellationTest {
    private val context: Context by lazy { ApplicationProvider.getApplicationContext() }
    private val card =
        LocalNotificationFormatter.conversationDismissalKey(
            ConversationTimelineTestIds.ACCOUNT_REF,
            ConversationTimelineTestIds.GROUP_ID,
        )

    /** A cancelled sweep still purges the expired message's playback copy. */
    @Test
    fun cancellingTheSweepMidEvictionStillPurgesTheExpiredPlaybackCopy() =
        runBlocking {
            val record =
                timelineRecord(messageId = EXPIRED, timelineAt = 1uL).copy(
                    media = MessageAttachments.acceptedOutcomes(listOf(reference())),
                )
            val scripted =
                ScriptedConversationLiveSubscriptions(
                    timelineScripts =
                        listOf(
                            ScriptedConversationTimelineSubscription(
                                TimelinePageFfi(messages = listOf(record), hasMoreBefore = false, hasMoreAfter = false),
                            ),
                        ),
                    group = conversationTimelineTestGroup(),
                )
            val controller =
                ConversationController(
                    appState = conversationTimelineTestAppState(scripted.subscriptions),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    startOnConstruction = true,
                )
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            (appContext.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication)
                ?.awaitStartupPlaybackSweepForTests()
            val voiceDir = File(appContext.cacheDir, MediaCacheDirs.VOICE)
            val copy =
                File(voiceDir, playbackPlaintextFileName(EXPIRED, 0, 1uL, "m4a")).apply {
                    parentFile?.mkdirs()
                    writeBytes(byteArrayOf(1))
                }
            try {
                awaitConversationCondition { controller.timeline.size == 1 }

                cancelQueuedEviction {
                    controller.evictExpiredMediaCaches(ConversationTimelineTestIds.ACCOUNT_REF, setOf(HASH))
                }
                assertFalse("the expired message's playback copy is purged despite cancellation", copy.exists())
            } finally {
                copy.delete()
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }

    /** An expired attachment outside the loaded rows purges only its own copy; every other clip is untouched. */
    @Test
    fun anExpiredAttachmentOutsideTheLoadedRowsLeavesEveryOtherCopyAlone() =
        runBlocking {
            val record =
                timelineRecord(messageId = PLAYING, timelineAt = 1uL).copy(
                    media = MessageAttachments.acceptedOutcomes(listOf(reference(OTHER_HASH))),
                )
            val scripted =
                ScriptedConversationLiveSubscriptions(
                    timelineScripts =
                        listOf(
                            ScriptedConversationTimelineSubscription(
                                TimelinePageFfi(messages = listOf(record), hasMoreBefore = false, hasMoreAfter = false),
                            ),
                        ),
                    group = conversationTimelineTestGroup(),
                )
            val controller =
                ConversationController(
                    appState = conversationTimelineTestAppState(scripted.subscriptions),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    startOnConstruction = true,
                )
            val cacheDir = ApplicationProvider.getApplicationContext<Context>().cacheDir
            val expiredCopy = playbackCopy(cacheDir, MediaCacheDirs.VOICE, EXPIRED, "m4a", HASH)
            val playingCopy = playbackCopy(cacheDir, MediaCacheDirs.VOICE, PLAYING, "m4a", OTHER_HASH)
            val otherChatCopy = playbackCopy(cacheDir, MediaCacheDirs.VIDEO, "f2f2", "mp4", OTHER_HASH.reversed())
            try {
                awaitConversationCondition { controller.timeline.size == 1 }
                controller.evictExpiredMediaCaches(ConversationTimelineTestIds.ACCOUNT_REF, setOf(HASH))
                assertFalse("the expired copy is purged though its row is not loaded", expiredCopy.exists())
                assertTrue("the loaded clip keeps its copy", playingCopy.exists())
                assertTrue("another chat's copy is untouched", otherChatCopy.exists())
            } finally {
                listOf(expiredCopy, playingCopy, otherChatCopy).forEach(File::delete)
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }

    /** The hourly sweep's path, which has no loaded rows, purges exactly the expired attachment's copy. */
    @Test
    fun theRetentionSweepPurgesExpiredCopiesByHashWithoutTouchingOthers() =
        runBlocking {
            val scripted = ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup())
            val appState = conversationTimelineTestAppState(scripted.subscriptions)
            val cacheDir = ApplicationProvider.getApplicationContext<Context>().cacheDir
            val expiredCopy = playbackCopy(cacheDir, MediaCacheDirs.VIDEO, EXPIRED, "mp4", HASH)
            val keptCopy = playbackCopy(cacheDir, MediaCacheDirs.VOICE, PLAYING, "m4a", OTHER_HASH)
            try {
                val purged =
                    appState.purgeRemovedMessagePlayback(
                        ConversationTimelineTestIds.ACCOUNT_REF,
                        "grp",
                        emptySet(),
                        setOf(HASH),
                    )
                assertEquals(setOf(EXPIRED), purged.map { it.messageIdHex }.toSet())
                assertFalse(expiredCopy.exists())
                assertTrue(keptCopy.exists())
            } finally {
                listOf(expiredCopy, keptCopy).forEach(File::delete)
            }
        }

    /** A cancelled hourly sweep still purges every pruned group's expired copies and leaves unexpired ones. */
    @Test
    fun aCancelledRetentionSweepStillPurgesEveryPrunedGroupsCopiesAndNoOthers() =
        runBlocking {
            val scripted = ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup())
            val appState = conversationTimelineTestAppState(scripted.subscriptions)
            val cacheDir = ApplicationProvider.getApplicationContext<Context>().cacheDir
            val secondHash = "ee".repeat(32)
            val firstGroupCopy = playbackCopy(cacheDir, MediaCacheDirs.VIDEO, EXPIRED, "mp4", HASH)
            val secondGroupCopy = playbackCopy(cacheDir, MediaCacheDirs.VOICE, "e2e2", "m4a", secondHash)
            val keptCopy = playbackCopy(cacheDir, MediaCacheDirs.VOICE, PLAYING, "m4a", OTHER_HASH)
            try {
                cancelQueuedEviction {
                    appState.applyRetentionSweepOutcomes(
                        ConversationTimelineTestIds.ACCOUNT_REF,
                        listOf(prunedOutcome("g1", HASH), prunedOutcome("g2", secondHash)),
                        handledGroupIdHex = null,
                    )
                }
                assertFalse("the first pruned group's copy is purged despite cancellation", firstGroupCopy.exists())
                assertFalse("a later pruned group is not abandoned", secondGroupCopy.exists())
                assertTrue("a copy of an attachment that did not expire stays", keptCopy.exists())
            } finally {
                listOf(firstGroupCopy, secondGroupCopy, keptCopy).forEach(File::delete)
            }
        }

    /** An unlink cancelling the sweep between MDK's prune and its report still applies it and purges playback. */
    @Test
    fun cancellingAnAdmittedSweepBeforeItsReportArrivesStillPurgesThePrunedCopy() =
        runBlocking {
            val entered = CountDownLatch(1)
            val reported = CountDownLatch(1)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val scripted = ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup())
            val appState =
                conversationTimelineTestAppState(
                    scripted.subscriptions,
                    marmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = sweepingMarmot(entered, reported)),
                    marmotIoDispatcher = io,
                )
            val cacheDir = ApplicationProvider.getApplicationContext<Context>().cacheDir
            val prunedCopy = playbackCopy(cacheDir, MediaCacheDirs.VIDEO, EXPIRED, "mp4", HASH)
            try {
                // Undispatched, the sweep runs until the native call moves to its own thread and blocks there.
                val sweep =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        appState.runAdmittedRetentionSweep(ConversationTimelineTestIds.ACCOUNT_REF, nowMillis = 1L)
                    }
                assertTrue("the sweep never reached MDK", entered.await(5, TimeUnit.SECONDS))
                sweep.cancel()
                reported.countDown()
                sweep.join()
                assertTrue(sweep.isCancelled)
                assertFalse("the committed prune's copy is purged despite cancellation", prunedCopy.exists())
            } finally {
                reported.countDown()
                prunedCopy.delete()
                io.close()
            }
        }

    /** Closing the chat before its sweep report arrives still purges notifications and playback, without publishing. */
    @Test
    fun closingTheChatBeforeItsSweepReportArrivesStillFinishesTheCleanupWithoutPublishing() {
        closeTheChatWhileItsSweepReportIsHeld(freshCardAfterClose = false)
    }

    /** A card posted after the chat closed belongs to a message the held sweep never saw, so its cleanup keeps it. */
    @Test
    fun cleanupFinishedAfterTheChatClosedKeepsACardPostedAfterClosing() {
        closeTheChatWhileItsSweepReportIsHeld(freshCardAfterClose = true)
    }

    /** Stopping pauses foreground sweeps; restarting past a deadline runs one sweep with dismissal and eviction. */
    @Test
    fun restartingAStoppedHostPastADeadlineRunsOneSweepWithDismissalAndEviction() =
        runBlocking {
            val sweeps = AtomicInteger(0)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val scripted = expiringVoiceNoteSubscriptions()
            val controller =
                ConversationController(
                    appState =
                        conversationTimelineTestAppState(
                            scripted.subscriptions,
                            marmotRuntime = AppMarmotRuntime("test", resumeSweepingMarmot(sweeps, nowMillis)),
                            marmotIoDispatcher = io,
                        ),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    clockMillis = nowMillis::get,
                    startOnConstruction = true,
                )
            val notifications = context.getSystemService(NotificationManager::class.java)
            val prunedCopy = playbackCopy(context.cacheDir, MediaCacheDirs.VOICE, EXPIRED, "m4a", HASH)
            try {
                awaitConversationCondition { controller.timeline.size == 1 && sweeps.get() == 1 }
                pumpMainLooper(steps = 10)
                postConversationCard(notifications)
                controller.setConversationHostStarted(false)
                pumpMainLooper(steps = 5)
                nowMillis.set(NOW_MILLIS + 5_000L)
                controller.signalForegroundSweepScheduleChanged()
                pumpMainLooper(steps = 15)
                assertEquals("stopped host must not run foreground sweeps", 1, sweeps.get())
                assertTrue("stopped host must leave playback copy untouched until sweep", prunedCopy.exists())

                controller.setConversationHostStarted(true)
                awaitConversationCondition {
                    sweeps.get() == 2 &&
                        !prunedCopy.exists() &&
                        (card.tag to card.id) !in notifications.activeNotifications.map { it.tag to it.id }
                }
                pumpMainLooper(steps = 15)
                assertEquals("restarting host must trigger exactly one resume sweep", 2, sweeps.get())
            } finally {
                prunedCopy.delete()
                ConversationCardPostedRegistry.clearPosted(card.tag, card.id)
                notifications.cancelAll()
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
            }
        }

    /** The open chat's sweep keeps a message waiting to be posted, but not a card whose content is being prepared. */
    @Test
    fun theOpenChatsSweepKeepsAWaitingMessage() =
        runBlocking {
            val sweeps = AtomicInteger(0)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val runtime = AppMarmotRuntime("test", resumeSweepingMarmot(sweeps, nowMillis))
            val scripted = expiringVoiceNoteSubscriptions()
            val controller =
                ConversationController(
                    appState =
                        conversationTimelineTestAppState(
                            scripted.subscriptions,
                            marmotRuntime = runtime,
                            marmotIoDispatcher = io,
                        ),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    clockMillis = nowMillis::get,
                    startOnConstruction = true,
                )
            val chat =
                ConversationCardScope(ConversationTimelineTestIds.ACCOUNT_REF, ConversationTimelineTestIds.GROUP_ID)
            try {
                awaitConversationCondition { controller.timeline.size == 1 && sweeps.get() == 1 }
                watchingConversationOpen(chat.accountRef, chat.groupIdHex) { isUnopened ->
                    ConversationCardPostSynchronizer.withRegisteredShow(card.tag, card.id, chat) { prepared ->
                        nowMillis.set(NOW_MILLIS + 5_000L)
                        controller.signalForegroundSweepScheduleChanged()
                        awaitConversationCondition { sweeps.get() == 2 }
                        assertTrue("the waiting message is kept", isUnopened())
                        assertFalse(
                            "a card prepared before the sweep is refused",
                            ConversationCardPostSynchronizer.isShowNotDismissed(prepared),
                        )
                    }
                }
            } finally {
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
            }
        }

    /** Queues eviction on the paused main looper, cancels its caller, then lets cleanup finish. */
    private suspend fun CoroutineScope.cancelQueuedEviction(evict: suspend () -> Unit) {
        val sweep =
            withContext(Dispatchers.Default) {
                val started =
                    this@cancelQueuedEviction.launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        evict()
                    }
                started.cancel()
                started
            }
        awaitConversationCondition { sweep.isCompleted }
        assertTrue("the sweep was cancelled before playback eviction completed", sweep.isCancelled)
    }

    /** Pumps Robolectric's main looper across brief pauses so asynchronous coroutines settle. */
    private fun pumpMainLooper(steps: Int) {
        repeat(steps) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
    }

    /** Counts retention sweeps and prunes once [nowMillis] crosses the test row's expiry boundary. */
    private fun resumeSweepingMarmot(
        sweeps: AtomicInteger,
        nowMillis: AtomicLong,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when {
                method.name.startsWith("sweepExpiredRetention") -> {
                    sweeps.incrementAndGet()
                    val outcome =
                        if (nowMillis.get() >= NOW_MILLIS + 1_000L) {
                            prunedOutcome(ConversationTimelineTestIds.GROUP_ID, HASH)
                        } else {
                            RetentionSweepGroupOutcomeFfi(
                                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                                status = RetentionSweepStatusFfi.NO_EXPIRED_MESSAGES,
                                prunedMessages = 0uL,
                                secretsDeleted = 0uL,
                                mediaCiphertextSha256 = emptyList(),
                                failureKind = null,
                            )
                        }
                    RetentionSweepReportFfi(groups = listOf(outcome))
                }
                method.name == "toString" -> "ResumeSweepingMarmotFake"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    private fun closeTheChatWhileItsSweepReportIsHeld(freshCardAfterClose: Boolean) =
        runBlocking {
            val entered = CountDownLatch(1)
            val reported = CountDownLatch(1)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val otherHash = "ee".repeat(32)
            val scripted = expiringVoiceNoteSubscriptions()
            val reports =
                listOf(prunedOutcome(ConversationTimelineTestIds.GROUP_ID, HASH), prunedOutcome("g2", otherHash))
            val controller =
                ConversationController(
                    appState =
                        conversationTimelineTestAppState(
                            scripted.subscriptions,
                            marmotRuntime = AppMarmotRuntime("test", sweepingMarmot(entered, reported, reports)),
                            marmotIoDispatcher = io,
                        ),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    clockMillis = nowMillis::get,
                    startOnConstruction = true,
                )
            val notifications = context.getSystemService(NotificationManager::class.java)
            val prunedCopy = playbackCopy(context.cacheDir, MediaCacheDirs.VOICE, EXPIRED, "m4a", HASH)
            val otherGroupCopy = playbackCopy(context.cacheDir, MediaCacheDirs.VIDEO, "e2e2", "mp4", otherHash)
            try {
                awaitConversationCondition { controller.timeline.size == 1 }
                postConversationCard(notifications)
                // The row is now past its deadline, so any later publication would drop it from the timeline.
                nowMillis.set(NOW_MILLIS + 5_000L)
                controller.signalForegroundSweepScheduleChanged()
                awaitConversationCondition { entered.count == 0L }
                controller.onCleared()
                if (freshCardAfterClose) postCardAfterTheSweepBoundary(notifications)
                reported.countDown()
                val scopeJob = checkNotNull(controller.controllerScope.coroutineContext[Job])
                awaitConversationCondition { scopeJob.isCompleted }
                assertFalse("the pruned row's playback copy is purged after the chat closed", prunedCopy.exists())
                assertFalse("another pruned group's copy is purged after the chat closed", otherGroupCopy.exists())
                val cards = notifications.activeNotifications.map { it.tag to it.id }
                assertEquals(
                    "only the card posted before the sweep is dismissed after the chat closed",
                    freshCardAfterClose,
                    card.tag to card.id in cards,
                )
                assertEquals("the closed chat's timeline is not republished", 1, controller.timeline.size)
            } finally {
                reported.countDown()
                listOf(prunedCopy, otherGroupCopy).forEach(File::delete)
                ConversationCardPostedRegistry.clearPosted(card.tag, card.id)
                notifications.cancelAll()
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
            }
        }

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

    /** Moves the clock a minute past both clocks so the card is later than the sweep boundary under either clock. */
    private fun postCardAfterTheSweepBoundary(notifications: NotificationManager) {
        val shadowNow = ShadowSystem.currentTimeMillis()
        val postedAtMillis = maxOf(System.currentTimeMillis(), shadowNow) + LATER_MESSAGE_MARGIN_MS
        ShadowSystemClock.advanceBy(Duration.ofMillis(postedAtMillis - shadowNow))
        postConversationCard(notifications, postedAtMillis)
    }

    /** Give each card its own generation so a delayed legacy reconciliation cannot republish the first card. */
    private fun postConversationCard(
        notifications: NotificationManager,
        recordedAtMs: Long? = null,
    ) {
        notifications.createNotificationChannel(
            NotificationChannel(TEST_CHANNEL, "Test", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val child = NotificationGroupChild(card.tag, card.id, UUID.randomUUID().toString())
        val builder = NotificationCompat.Builder(context, TEST_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info)
        val notification = UserEventNotificationGroup.decorateChild(context, builder, child, silent = true).build()
        ConversationCardPostSynchronizer.withLock(card.tag, card.id, ConversationCardOp.SHOW_NOTIFY) {
            synchronized(UserEventNotificationGroup.mutationLock) {
                notifications.notify(card.tag, card.id, notification)
                // The original card is platform-only. Only the later card has a current-process write receipt.
                if (recordedAtMs != null) {
                    ConversationCardPostedRegistry.markPosted(card.tag, card.id, recordedAtMs, child.generation)
                }
            }
        }
    }

    /** An engine whose sweep commits a prune on entry and hands back its report only once [reported] opens. */
    private fun sweepingMarmot(
        entered: CountDownLatch,
        reported: CountDownLatch,
        groups: List<RetentionSweepGroupOutcomeFfi> = listOf(prunedOutcome("g1", HASH)),
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when {
                // The unsigned timestamp parameter mangles the JVM name, so match its stem.
                method.name.startsWith("sweepExpiredRetention") -> {
                    entered.countDown()
                    check(reported.await(5, TimeUnit.SECONDS)) { "the test never released the sweep report" }
                    RetentionSweepReportFfi(groups = groups)
                }
                method.name == "toString" -> "SweepingMarmotFake"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    /** One pruned group whose only expired attachment has [ciphertextSha256]. */
    private fun prunedOutcome(
        groupIdHex: String,
        ciphertextSha256: String,
    ) = RetentionSweepGroupOutcomeFfi(
        groupIdHex = groupIdHex,
        status = RetentionSweepStatusFfi.PRUNED,
        prunedMessages = 1uL,
        secretsDeleted = 0uL,
        mediaCiphertextSha256 = listOf(ciphertextSha256),
        failureKind = null,
    )

    /** Creates one legacy playback fixture after any process-startup sweep on [cacheDir] has settled. */
    private fun playbackCopy(
        cacheDir: File,
        directory: String,
        messageId: String,
        extension: String,
        hash: String,
    ): File {
        if (cacheDir == context.cacheDir) {
            runBlocking {
                (context.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication)
                    ?.awaitStartupPlaybackSweepForTests()
            }
        }
        return File(File(cacheDir, directory), playbackPlaintextFileName(messageId, 0, 1uL, extension, hash)).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
    }

    private fun reference(ciphertextSha256: String = HASH) =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = ciphertextSha256,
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
        const val PLAYING = "a1a1"
        val OTHER_HASH = "dd".repeat(32)
        val HASH = "aa".repeat(32)
        const val NOW_MILLIS = 1_700_000_000_000L
        const val LATER_MESSAGE_MARGIN_MS = 60_000L
        const val TEST_CHANNEL = "expiry-test"
    }
}
