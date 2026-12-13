package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decrypted voice and video playback copies are written only by known writers using the shared message-id name,
 * and every expiry, retention and delete-for-everyone path purges them, so a removed message leaves no plaintext.
 */
class PlaybackPlaintextPurgeCoverageTest {
    private val root = "src/main/java/dev/ipf/whitenoise/android"

    /** Every code user of a playback directory is reviewed against the purge. */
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
        // RawVoicePlaybackPlayer and VoiceReviewComposer materialize short-lived ephemeral voice-draft
        // decodes deleted immediately on close()/use {} inside MediaCacheDirs.VOICE, and VoiceDraftCipher
        // sweeps any orphaned voice-draft playback temp files on startup (#5132).
        assertEquals(
            sortedSetOf(
                "audio/RawVoicePlaybackPlayer.kt",
                "audio/VoiceDraftCipher.kt",
                "media/AttachmentPlaintextCache.kt",
                "media/MediaCacheDirs.kt",
                "media/MediaPipeline.kt",
                "media/PlaybackPlaintextPurge.kt",
                "state/ManageStorageCaches.kt",
                "ui/conversation/composer/VoiceReviewComposer.kt",
                "ui/conversation/media/MediaIo.kt",
                "ui/conversation/media/MediaVideoCache.kt",
                "ui/conversation/media/MediaVoice.kt",
            ),
            users,
        )
    }

    /** Playback writers share one name format and the purge fences and defers as designed. */
    @Test
    fun playbackWritersUseTheSharedMessageIdName() {
        listOf("ui/conversation/media/MediaVoice.kt", "ui/conversation/media/MediaVideoCache.kt").forEach { path ->
            val source = appModuleSource("$root/$path")
            assertTrue("$path names playback copies by message id", "playbackPlaintextFileName(" in source)
            assertTrue("$path names playback copies by ciphertext hash", "reference.ciphertextSha256" in source)
        }
        val purge = appModuleSource("$root/media/PlaybackPlaintextPurge.kt")
        assertTrue(purge.contains("listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)"))
        val named = purge.functionBody("purgeMessagePlaybackPlaintext")
        assertTrue("a purge fences its messages' publications", "fenceMessagePublications(" in named)
        assertFalse("no purge removes every copy", "purgeAllPlaybackPlaintext" in purge)
        val deletion = purge.functionBody("deletePlaybackPlaintext")
        assertTrue("purge defers held copies to their release", "deleteNowOrOnRelease(" in deletion)
    }

    /** Expiry, retention and delete paths each reach the playback purge. */
    @Test
    fun expiryRetentionAndDeletePathsPurgePlaybackCopies() {
        val expiry =
            appModuleSource("$root/state/ConversationControllerMedia.kt").functionBody("evictExpiredMediaCaches")
        assertTrue("open-conversation expiry purges", "purgeExpiredMessagePlayback(" in expiry)
        assertTrue("expiry eviction survives cancellation", "withContext(NonCancellable)" in expiry)

        // MDK reports a committed prune once: an admitted sweep and the cleanup its report drives share one
        // non-cancellable block, and a chat closed meanwhile is not republished.
        val foreground =
            appModuleSource("$root/state/ConversationControllerExpirySweep.kt")
                .functionBody("runForegroundDisappearingMessageSweep")
        val admitted = foreground.substringAfter("withContext(NonCancellable)", missingDelimiterValue = "")
        assertTrue(
            "an open chat's sweep report and its cleanup survive the chat closing",
            "appState.runRetentionSweep(" in admitted && "evictExpiredMediaCaches(" in admitted,
        )
        assertTrue(
            "a chat closed during its sweep is not republished",
            Regex("""ensureActive\(\)\s*publishTimelineFromIndexes\(\)""").containsMatchIn(admitted),
        )
        val background =
            appModuleSource("$root/state/AppStateRetentionSweep.kt").functionBody("runAdmittedRetentionSweep")
        assertTrue(
            "an admitted background sweep survives cancellation",
            "withContext(NonCancellable) { runRetentionSweep(" in background,
        )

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
        assertTrue("expiry purge matches copies by ciphertext hash", "expiredCiphertextSha256" in expired)
        assertFalse("expiry purge has no wide fallback", "includeUnnamed" in removal)
        val purge = removal.functionBody("purgeRemovedMessagePlayback")
        assertTrue("a removed message's voice clip stops first", "VoicePlaybackController.stop()" in purge)
        assertTrue("file deletion runs off the main thread", "Dispatchers.IO" in purge)
    }
}
