package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decrypted voice and video playback copies are strictly ephemeral with randomized metadata-free filenames allocated
 * through [EphemeralPlaybackStore], deleted on playback stop, screen exit, app backgrounding, and startup sweep, and
 * purged off the main thread on every expiry, retention, and delete-for-everyone path (#674, #5397).
 */
class PlaybackPlaintextPurgeCoverageTest {
    private val root = "src/main/java/dev/ipf/whitenoise/android"

    /** Every code user of a playback directory is reviewed against the ephemeral store and purge. */
    @Test
    fun everyPlaybackDirectoryUserIsReviewed() {
        val users =
            appModuleFile(root)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> file.readText().let { "MediaCacheDirs.VOICE" in it || "MediaCacheDirs.VIDEO" in it } }
                .map { it.relativeTo(appModuleFile(root)).invariantSeparatorsPath }
                .toSortedSet()

        // A new entry here is a new reader or writer of decrypted playback copies: allocate randomized filenames
        // through EphemeralPlaybackStore and make sure lifecycle retirement, background/startup sweeps, and message
        // purges reach them before adding it (#5397).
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
                "ui/conversation/media/MediaVideoCache.kt",
                "ui/conversation/media/MediaVoiceCache.kt",
                "ui/conversation/media/VideoExport.kt",
            ),
            users,
        )
    }

    /** Playback writers allocate randomized ephemeral names without message metadata, and purge/sweep reach them. */
    @Test
    fun playbackWritersUseRandomizedEphemeralFilesWithoutMetadata() {
        listOf("ui/conversation/media/MediaVoiceCache.kt", "ui/conversation/media/MediaVideoCache.kt").forEach { path ->
            val source = appModuleSource("$root/$path")
            assertFalse("$path must not write metadata-bearing filenames", "playbackPlaintextFileName(" in source)
            assertTrue("$path tracks ephemeral copies in EphemeralPlaybackStore", "EphemeralPlaybackStore." in source)
            assertTrue(
                "$path publishes via publishEphemeralPlaybackSource",
                "publishEphemeralPlaybackSource(" in source,
            )
            assertTrue("$path tracks ciphertext hash in memory for purge", "reference.ciphertextSha256" in source)
        }
        val purge = appModuleSource("$root/media/PlaybackPlaintextPurge.kt")
        assertTrue(purge.contains("listOf(MediaCacheDirs.VOICE, MediaCacheDirs.VIDEO)"))
        val named = purge.functionBody("purgeMessagePlaybackPlaintext")
        assertTrue("a purge fences its messages' publications", "fenceMessagePublications(" in named)
        assertTrue("a purge deletes tracked ephemeral copies", "EphemeralPlaybackStore.purgeMessages(" in named)
        assertFalse("no purge removes every copy", "purgeAllPlaybackPlaintext" in purge)
        val deletion = purge.functionBody("deletePlaybackPlaintext")
        assertTrue("purge defers held copies to their release", "deleteNowOrOnRelease(" in deletion)
        val sweep = purge.functionBody("sweepEphemeralPlaybackPlaintext")
        assertTrue(
            "sweep fences pending publications before sweeping",
            "fenceEphemeralPlaybackBackgroundPublications(" in sweep,
        )
        assertTrue("sweep clears unheld playback files at any age", "clearUnheldFiles(" in sweep)
    }

    /** Playback stop, screen exit, app backgrounding, task removal, and startup all retire ephemeral playback files. */
    @Test
    fun ephemeralPlaybackFilesAreRetiredAcrossStopScreenExitBackgroundAndStartup() {
        val voiceController = appModuleSource("$root/audio/VoicePlaybackController.kt")
        assertTrue(
            "VoicePlaybackController holds ephemeral playback files across prepare/play",
            "ephemeralHold.withPreparedFile(" in voiceController.functionBody("play"),
        )
        assertTrue(
            "VoicePlaybackController retires ephemeral playback files on teardown",
            "ephemeralHold.releaseActive()" in voiceController.functionBody("releasePlayerInternal"),
        )
        val videoCache = appModuleSource("$root/ui/conversation/media/MediaVideoCache.kt")
        val videoHold = videoCache.functionBody("HoldCacheFileWhileComposed")
        assertTrue("video viewer retires ephemeral copies on ON_STOP and dispose", "ON_STOP" in videoHold)
        val videoLifecycle = appModuleSource("$root/ui/conversation/media/EphemeralVideoLifecycle.kt")
        assertTrue(
            "video viewer acquires live holds atomically and retires tracked files",
            "EphemeralPlaybackStore.tryAcquireLiveHold(file)" in videoLifecycle &&
                "EphemeralPlaybackStore.retireIfTracked(file)" in videoLifecycle,
        )
        listOf(
            "voice rows" to "$root/ui/conversation/media/MediaVoiceCache.kt",
            "video surfaces" to "$root/ui/conversation/media/MediaVideoCache.kt",
            "media library voice rows" to "$root/ui/medialibrary/MediaLibraryVoiceTab.kt",
        ).forEach { (surface, path) ->
            val src = appModuleSource(path)
            assertTrue("$surface retire ephemeral copies on disposal", "RetireEphemeralPlaybackFileOnDispose(" in src)
        }
        assertTrue(
            "startup sweep removes orphaned and legacy playback files regardless of age",
            "sweepEphemeralPlaybackPlaintext(context.cacheDir)" in
                appModuleSource("$root/ui/conversation/media/MediaIo.kt").functionBody("sweepStaleSharedMedia"),
        )
        val app = appModuleSource("$root/WhiteNoiseApplication.kt")
        val onCreateBody = app.functionBody("onCreate")
        assertTrue(
            "application startup resets foreground state and sweeps pre-existing playback files",
            "beginStartupSweepGeneration()" in onCreateBody &&
                "sweepEphemeralPlaybackPlaintext(" in onCreateBody &&
                "maxGeneration = startupGeneration" in onCreateBody,
        )
        val bgSweepBody =
            appModuleSource("$root/state/RemovedMessagePlaybackPurge.kt")
                .functionBody("scheduleBackgroundDraftFlushAndSharedMediaSweep")
        assertTrue(
            "background sweep retires ephemeral playback files bounded by the synchronously fenced generation",
            "sweepEphemeralPlaybackPlaintext(" in bgSweepBody &&
                "retireHeld = true" in bgSweepBody &&
                "maxGeneration = sweepGeneration" in bgSweepBody &&
                "fencePending = false" in bgSweepBody,
        )
        assertTrue(
            "task removal runs the background sweep after stopping voice playback",
            "scheduleBackgroundDraftFlushAndSharedMediaSweep()" in
                appModuleSource("$root/state/AppState.kt").functionBody("onTaskRemoved"),
        )
    }

    /** Background fencing, single-flight abandonment retirement, and transcription lease retirement stay wired. */
    @Test
    fun ephemeralPlaybackHardeningGuardsStayWired() {
        val videoCache = appModuleSource("$root/ui/conversation/media/MediaVideoCache.kt")
        assertTrue(
            "backgrounding synchronously fences pending playback publications",
            "fenceEphemeralPlaybackBackgroundPublications(" in
                appModuleSource("$root/state/RemovedMessagePlaybackPurge.kt")
                    .functionBody("scheduleBackgroundDraftFlushAndSharedMediaSweep"),
        )
        assertTrue(
            "single-flight materialization retires abandoned ephemeral outputs",
            "retireAbandonedEphemeralMaterialization" in videoCache &&
                "retireAbandonedEphemeralMaterialization" in
                appModuleSource("$root/ui/conversation/media/MediaVoiceCache.kt"),
        )
        assertTrue(
            "transcription uses a dedicated lease that retires rematerialized copies",
            "withTranscriptionAudioLease(" in
                appModuleSource("$root/ui/conversation/media/AudioTranscription.kt"),
        )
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
        val backgroundAdmitted = background.substringAfter("withContext(NonCancellable)", missingDelimiterValue = "")
        assertTrue(
            "an admitted background sweep survives cancellation",
            "runRetentionSweep(" in backgroundAdmitted,
        )

        val sweepSource = appModuleSource("$root/state/AppStateRetentionSweep.kt")
        val outcomes = sweepSource.functionBody("applyRetentionSweepOutcomes")
        assertTrue("closed-group retention sweep evicts expired media", "evictExpiredRetentionMedia(" in outcomes)
        val eviction = sweepSource.functionBody("evictExpiredRetentionMedia")
        assertTrue("closed-group retention sweep purges", "purgeRemovedMessagePlayback(" in eviction)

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
