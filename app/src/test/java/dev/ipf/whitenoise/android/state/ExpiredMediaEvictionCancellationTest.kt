package dev.ipf.whitenoise.android.state

import android.content.Context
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Expiry eviction runs through the playback purge even when the sweep that started it is cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ExpiredMediaEvictionCancellationTest {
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
            val voiceDir = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, MediaCacheDirs.VOICE)
            val copy =
                File(voiceDir, playbackPlaintextFileName(EXPIRED, 0, 1uL, "m4a")).apply {
                    parentFile?.mkdirs()
                    writeBytes(byteArrayOf(1))
                }
            try {
                awaitConversationCondition { controller.timeline.size == 1 }

                // Undispatched, eviction runs until its first real suspension (the disk eviction on IO); the
                // cancellation then lands before the playback purge would otherwise run.
                val sweep =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.evictExpiredMediaCaches(ConversationTimelineTestIds.ACCOUNT_REF, setOf(HASH))
                    }
                sweep.cancel()
                sweep.join()

                assertTrue(sweep.isCancelled)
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

    /**
     * The hourly sweep's outcome handling purges every pruned group's expired copies even when cancelled after the
     * first group starts, and leaves copies of attachments that did not expire alone.
     */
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
                // Undispatched, the first group runs until its disk eviction on IO; the cancellation lands there.
                val sweep =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        appState.applyRetentionSweepOutcomes(
                            ConversationTimelineTestIds.ACCOUNT_REF,
                            listOf(prunedOutcome("g1", HASH), prunedOutcome("g2", secondHash)),
                            handledGroupIdHex = null,
                        )
                    }
                sweep.cancel()
                sweep.join()

                assertFalse("the first pruned group's copy is purged despite cancellation", firstGroupCopy.exists())
                assertFalse("a later pruned group is not abandoned", secondGroupCopy.exists())
                assertTrue("a copy of an attachment that did not expire stays", keptCopy.exists())
            } finally {
                listOf(firstGroupCopy, secondGroupCopy, keptCopy).forEach(File::delete)
            }
        }

    /**
     * A schedule cancelled by an unlink can stop the hourly sweep after MDK commits a prune and before its report
     * arrives. The report is still applied, so the pruned message's playback copy does not stay on disk.
     */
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

    /** An engine whose sweep commits a prune on entry and hands back its report only once [reported] opens. */
    private fun sweepingMarmot(
        entered: CountDownLatch,
        reported: CountDownLatch,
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
                    RetentionSweepReportFfi(groups = listOf(prunedOutcome("g1", HASH)))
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

    private fun playbackCopy(
        cacheDir: File,
        directory: String,
        messageId: String,
        extension: String,
        hash: String,
    ): File =
        File(File(cacheDir, directory), playbackPlaintextFileName(messageId, 0, 1uL, extension, hash)).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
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
    }
}
