package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decrypted voice and video playback copies are written only by known writers using the shared message-id name,
 * and every expiry, retention and delete-for-everyone path purges them, so a removed message leaves no plaintext.
 */
class PlaybackPlaintextPurgeCoverageTest {
    private val root = "src/main/java/dev/ipf/whitenoise/android"

    @Test
    fun everyPlaybackDirectoryUserIsReviewed() {
        val users =
            appModuleFile(root)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> file.readText().let { "MediaCacheDirs.VOICE" in it || "MediaCacheDirs.VIDEO" in it } }
                .map { it.relativeTo(appModuleFile(root)).invariantSeparatorsPath }
                .toSortedSet()

        // A new entry here is a new reader or writer of decrypted playback copies: name its files with
        // playbackPlaintextFileName and make sure the purge reaches them before adding it.
        assertEquals(
            sortedSetOf(
                "media/AttachmentPlaintextCache.kt",
                "media/MediaCacheDirs.kt",
                "media/MediaPipeline.kt",
                "media/PlaybackPlaintextPurge.kt",
                "state/ManageStorageCaches.kt",
                "ui/conversation/media/MediaIo.kt",
                "ui/conversation/media/MediaVideoCache.kt",
                "ui/conversation/media/MediaVoice.kt",
            ),
            users,
        )
    }

    @Test
    fun playbackWritersUseTheSharedMessageIdName() {
        listOf("ui/conversation/media/MediaVoice.kt", "ui/conversation/media/MediaVideoCache.kt").forEach { path ->
            val source = appModuleSource("$root/$path")
            assertTrue("$path names playback copies by message id", "playbackPlaintextFileName(" in source)
        }
        val purge = appModuleSource("$root/media/PlaybackPlaintextPurge.kt")
        assertTrue(purge.contains("listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)"))
        val named = purge.functionBody("purgeMessagePlaybackPlaintext")
        assertTrue("a named purge fences its messages' publications", "fenceMessagePublications(" in named)
        val unnamed = purge.functionBody("purgeAllPlaybackPlaintext")
        assertTrue("an unnamed purge fences every publication", "fenceAllPublications(" in unnamed)
        val deletion = purge.functionBody("deletePlaybackPlaintext")
        assertTrue("purge defers held copies to their release", "deleteNowOrOnRelease(" in deletion)
    }

    @Test
    fun expiryRetentionAndDeletePathsPurgePlaybackCopies() {
        val expiry =
            appModuleSource("$root/state/ConversationControllerMedia.kt").functionBody("evictExpiredMediaCaches")
        assertTrue("open-conversation expiry purges", "purgeExpiredMessagePlayback(" in expiry)
        assertTrue("expiry eviction survives cancellation", "withContext(NonCancellable)" in expiry)

        val retention =
            appModuleSource("$root/state/AppStateRetentionSweep.kt").functionBody("processRetentionSweepOutcome")
        assertTrue("closed-group retention sweep purges", "purgeRemovedMessagePlayback(" in retention)

        val remoteDelete =
            appModuleSource("$root/state/AppStateNotificationContent.kt").functionBody("handleNotificationContentEvent")
        assertTrue("delete-for-everyone events purge", "removeDeletedMessageMedia(" in remoteDelete)

        val localDelete =
            appModuleSource("$root/state/DisplayThumbnailRetention.kt").functionBody("deleteMessageForEveryone")
        assertTrue("local delete-for-everyone purges", "removeDeletedMessageMedia(" in localDelete)

        val removal = appModuleSource("$root/state/RemovedMessagePlaybackPurge.kt")
        val deleted = removal.functionBody("removeDeletedMessageMedia")
        val cleanups =
            listOf("purgeRemovedMessagePlayback(", "removeMediaDiskCacheEntry(", "removeMessageDisplayThumbnails(")
        cleanups.forEach {
            assertTrue("deleted-message cleanup calls $it", it in deleted)
        }
        val expired = removal.functionBody("purgeExpiredMessagePlayback")
        assertTrue("expiry purge falls back to every copy when unresolved", "!expired.allResolved" in expired)
        val purge = removal.functionBody("purgeRemovedMessagePlayback")
        assertTrue("a removed message's voice clip stops first", "VoicePlaybackController.stop()" in purge)
        assertTrue("file deletion runs off the main thread", "Dispatchers.IO" in purge)
    }
}
