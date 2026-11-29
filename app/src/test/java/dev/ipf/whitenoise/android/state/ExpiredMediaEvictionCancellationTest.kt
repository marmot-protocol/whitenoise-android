package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.playbackPlaintextFileName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Expiry eviction runs through the playback purge even when the sweep that started it is cancelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ExpiredMediaEvictionCancellationTest {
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
        val HASH = "aa".repeat(32)
    }
}
