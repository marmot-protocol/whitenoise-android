package dev.ipf.whitenoise.android.media

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.AppForegroundActivities
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackEphemeralHold
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.state.stopPausedVoicePlayback
import dev.ipf.whitenoise.android.ui.conversation.media.BackgroundFenceRetry
import dev.ipf.whitenoise.android.ui.conversation.media.HoldCacheFileWhileComposed
import dev.ipf.whitenoise.android.ui.conversation.media.VIDEO_VIEWER_PLAY_PAUSE_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.VideoResumeHandle
import dev.ipf.whitenoise.android.ui.conversation.media.VideoResumePositions
import dev.ipf.whitenoise.android.ui.conversation.media.VideoViewerSurface
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVoiceAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.handleVideoViewerPlayerError
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.publishEphemeralPlaybackSource
import dev.ipf.whitenoise.android.ui.conversation.media.rememberBackgroundFenceRetry
import dev.ipf.whitenoise.android.ui.conversation.media.rememberVideoResumeHandle
import dev.ipf.whitenoise.android.ui.conversation.media.restoreInto
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentContentKey
import dev.ipf.whitenoise.android.ui.conversation.media.videoViewerPlayerKey
import dev.ipf.whitenoise.android.ui.conversation.media.withLocalUploadVideoExport
import dev.ipf.whitenoise.android.ui.conversation.media.withTranscriptionAudioLease
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor

/**
 * Edge-case hardening regressions for #5397 covering cancellation during IO hold validation, in-prepare expiry
 * revocation, background paused-voice cleanup, background publication fencing, export removal fencing, unadopted
 * resume/focus-denied voice files, post-completion seek/rematerialization, and standalone viewer resume fallback.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EphemeralPlaybackEdgeHardeningTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var previousExecutor: Executor
    private val deferredDeletes = EphemeralTestQueuedExecutor()

    /** Installs a queued deferred-delete executor and resets playback state before each test. */
    @Before
    fun setUp() {
        previousExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = deferredDeletes
        setEphemeralPlaybackAppBackgrounded(false)
        VoicePlaybackController.attach(context)
        VoicePlaybackController.stop()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        deferredDeletes.drain()
    }

    /** Clears background flags, restores the voice player factory, and drains deferred deletions. */
    @After
    fun tearDown() {
        setEphemeralPlaybackAppBackgrounded(false)
        VoicePlaybackController.stop()
        restoreDefaultTestVoicePlayerFactory()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        deferredDeletes.drain()
        EphemeralPlaybackStore.forgetUnder(context.cacheDir)
        AttachmentPlaintextCache.purgeOnReleaseExecutor = previousExecutor
    }

    /** Cancellation while VoicePlaybackEphemeralHold validates or prepares a file never leaks a cache hold. */
    @Test
    fun cancellationDuringVoiceHoldPreparationReleasesHoldAndDeletesFile() =
        runTest {
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 1uL)
            val voiceFile =
                materializeVoiceAttachmentSource(context, "cancel-voice-hold", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            val hold = VoicePlaybackEphemeralHold()
            val entered = CompletableDeferred<Unit>()
            val never = CompletableDeferred<Unit>()

            val job =
                launch(Dispatchers.Default) {
                    hold.withPreparedFile(voiceFile, hasActivePlayer = { false }) {
                        entered.complete(Unit)
                        never.await()
                        VoicePlaybackController.PlaybackStartResult.Started
                    }
                }
            entered.await()
            job.cancelAndJoin()
            deferredDeletes.drain()

            assertFalse("cancelled hold preparation must delete the ephemeral file", voiceFile.exists())
            assertNull(cachedVoiceAttachmentFile(context, "cancel-voice-hold", 0, ref))
        }

    /** Cancellation inside withTranscriptionAudioLease (existing or rematerialized) never leaks a hold. */
    @Test
    fun cancellationDuringTranscriptionLeaseNeverLeaksHold() =
        runTest {
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 2uL)
            val existingFile =
                materializeVoiceAttachmentSource(context, "cancel-transcribe-existing", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(5, 6, 7, 8))
                }
            val entered = CompletableDeferred<Unit>()
            val never = CompletableDeferred<Unit>()

            val job =
                launch(Dispatchers.Default) {
                    withTranscriptionAudioLease(file = existingFile, rematerialize = null) {
                        entered.complete(Unit)
                        never.await()
                    }
                }
            entered.await()
            job.cancelAndJoin()
            EphemeralPlaybackStore.retireIfTracked(existingFile)
            deferredDeletes.drain()

            assertFalse("released existing transcription hold must allow retirement deletion", existingFile.exists())
        }

    /** Disappearing-message hash-only expiry during suspended voice preparation refuses start and deletes the file. */
    @Test
    fun hashOnlyExpiryDuringVoicePrepareRefusesPlaybackAndDeletesFile() =
        runTest {
            val hash = "ab".repeat(32)
            val messageId = "expire-during-prepare"
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 3uL, ciphertextSha256 = hash)
            val voiceFile =
                materializeVoiceAttachmentSource(context, messageId, 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            val enteredPrepare = CompletableDeferred<Unit>()
            val releasePrepare = CompletableDeferred<Unit>()
            installTestVoicePlayerFactory { _, _ ->
                enteredPrepare.complete(Unit)
                runBlocking { releasePrepare.await() }
                EphemeralTestFakeVoicePlayer()
            }

            val playDeferred =
                async(Dispatchers.Default) {
                    VoicePlaybackController.play(
                        "$messageId#0#3",
                        voiceFile,
                        source = VoicePlaybackSource("acct-1", "group-1", messageId, "Chat"),
                    )
                }
            enteredPrepare.await()
            val purged = purgeMessagePlaybackPlaintext(context.cacheDir, emptySet(), setOf(hash))
            assertEquals(setOf(messageId), purged.map { it.messageIdHex }.toSet())
            releasePrepare.complete(Unit)

            assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, playDeferred.await())
            deferredDeletes.drain()
            assertFalse("revoked voice file must not remain on disk", voiceFile.exists())
            assertNull(VoicePlaybackController.state.value.key)
        }

    /** Backgrounding stops paused voice playback and deletes its file while keeping active playback running. */
    @Test
    fun backgroundingStopsPausedVoicePlaybackWhilePreservingActivePlayback() =
        runTest {
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer() }
            val ref1 = ephemeralTestReference("audio/mp4", sourceEpoch = 4uL)
            val pausedFile =
                materializeVoiceAttachmentSource(context, "paused-bg-voice", 0, ref1) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("paused-bg-voice#0#4", pausedFile),
            )
            VoicePlaybackController.pause()

            stopPausedVoicePlayback()
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertNull("paused voice player must stop on backgrounding", VoicePlaybackController.state.value.key)
            assertFalse("paused voice ephemeral file must delete on backgrounding", pausedFile.exists())

            val ref2 = ephemeralTestReference("audio/mp4", sourceEpoch = 5uL)
            val playingFile =
                materializeVoiceAttachmentSource(context, "playing-bg-voice", 0, ref2) {
                    AttachmentPlaintext.Bytes(byteArrayOf(4, 5, 6))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("playing-bg-voice#0#5", playingFile),
            )
            stopPausedVoicePlayback()
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertEquals("playing-bg-voice#0#5", VoicePlaybackController.state.value.key)
            assertTrue("active playing voice file stays alive while playing", playingFile.exists())
        }

    /** Foreground publications are rejected while backgrounded or with stale generation; autoplay chain still runs. */
    @Test
    fun backgroundFenceRejectsNewAndStalePublicationsWhileAllowingBackgroundAutoplay() =
        runTest {
            val videoRef = ephemeralTestReference("video/mp4", sourceEpoch = 6uL)
            val preBgGen = EphemeralPlaybackStore.currentBackgroundGeneration()

            setEphemeralPlaybackAppBackgrounded(true, context.cacheDir)
            val blocked =
                runCatching {
                    materializeVideoAttachment(context, "bg-new-video", 0, videoRef) { byteArrayOf(1, 2, 3) }
                }
            assertTrue(blocked.exceptionOrNull() is EphemeralPlaybackBackgroundFencedException)
            assertTrue(File(context.cacheDir, MediaCacheDirs.VIDEO).listFiles().orEmpty().isEmpty())

            // Background voice autoplay chain explicitly opts in to continue playback while backgrounded.
            val voiceRef = ephemeralTestReference("audio/mp4", sourceEpoch = 7uL)
            val chainedFile =
                materializeVoiceAttachmentSource(
                    context = context,
                    messageIdHex = "bg-autoplay-voice",
                    attachmentIndex = 0,
                    reference = voiceRef,
                    allowWhileBackgrounded = true,
                ) { AttachmentPlaintext.Bytes(byteArrayOf(9, 8, 7)) }
            assertTrue(chainedFile.exists())
            // A background sweep preserves background-allowed autoplay entries, while a full session wipe deletes them.
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertTrue("background sweep must preserve allowWhileBackgrounded autoplay file", chainedFile.exists())
            assertEquals(chainedFile, cachedVoiceAttachmentFile(context, "bg-autoplay-voice", 0, voiceRef))
            wipeSessionAttachmentPlaintext(context.cacheDir, context.noBackupFilesDir) { _, err -> throw err }
            deferredDeletes.drain()
            assertFalse("session wipe must delete allowWhileBackgrounded autoplay file", chainedFile.exists())

            // Returning to foreground still rejects a request whose generations were captured before backgrounding.
            setEphemeralPlaybackAppBackgrounded(false, context.cacheDir)
            val staleSlot = EphemeralPlaybackSlot(context.cacheDir, MediaCacheDirs.VIDEO, "stale-pre-bg", 0, 6uL)
            val staleOutcome =
                runCatching {
                    publishEphemeralPlaybackSource(
                        slot = staleSlot,
                        attachmentKey = AttachmentCachePublication.attachmentKey("stale-pre-bg", 0, 6uL),
                        ciphertextSha256 = null,
                        previewMediaType = "video/*",
                        expectedBackgroundGeneration = preBgGen,
                    ) { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3)) }
                }
            assertTrue(staleOutcome.exceptionOrNull() is EphemeralPlaybackBackgroundFencedException)
            assertTrue(File(context.cacheDir, MediaCacheDirs.VIDEO).listFiles().orEmpty().isEmpty())
        }

    /** Local-upload video export aborts before publication and deletes its temp file when the message expires. */
    @Test
    fun localUploadVideoExportAbortsAndDeletesTempFileOnMessageRemoval() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 0uL, ciphertextSha256 = "cd".repeat(32))
            val videoDir = File(context.cacheDir, MediaCacheDirs.VIDEO)
            val fence = AttachmentCachePublication.captureMessageFence()
            var publishedToGallery = false

            val result =
                runCatching {
                    withLocalUploadVideoExport(
                        context = context,
                        cachedPlaybackFile = null,
                        reference = ref,
                        lookup = { null },
                        acquireSource = { AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4)) },
                        isMessageCurrent = {
                            AttachmentCachePublication.isMessageFenceCurrent(
                                fence,
                                "removed-export",
                                ref.ciphertextSha256,
                            )
                        },
                    ) { export ->
                        // Message expires just before gallery publication.
                        AttachmentCachePublication.fenceMessagePublications(listOf("removed-export"))
                        export.assertCurrent()
                        publishedToGallery = true
                    }
                }
            deferredDeletes.drain()

            assertTrue(result.exceptionOrNull() is IOException)
            assertFalse("removed message must never publish to gallery", publishedToGallery)
            assertTrue("export temp file must delete after removal abort", videoDir.listFiles().orEmpty().isEmpty())
        }

    /** Resuming a paused voice note with a newly materialized sibling file retires the unadopted file immediately. */
    @Test
    fun resumingPausedVoiceWithDifferentFileRetiresUnadoptedIncomingFile() =
        runTest {
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer() }
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 8uL)
            val file1 =
                materializeVoiceAttachmentSource(context, "voice-resume-retire", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-resume-retire#0#8", file1),
            )
            VoicePlaybackController.pause()

            // Retire file1 from reusable lookup so a second copy materializes while file1 is still held by the player.
            assertTrue(EphemeralPlaybackStore.retireIfTracked(file1))
            val file2 =
                materializeVoiceAttachmentSource(context, "voice-resume-retire", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertTrue(file2.absolutePath != file1.absolutePath)

            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Resumed,
                VoicePlaybackController.play("voice-resume-retire#0#8", file2),
            )
            deferredDeletes.drain()
            assertTrue("active paused player's original file stays alive", file1.exists())
            assertFalse("unadopted incoming file on Resumed must be retired and deleted", file2.exists())
        }

    /** Standalone viewer retains resume position across ON_STOP ephemeral file replacement via fallback positions. */
    @Test
    fun standaloneViewerFallbackResumePositionsSurviveOnStopFileReplacement() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 9uL)
            val contentKey = videoAttachmentContentKey("standalone-resume", 0, ref)
            val file1 = materializeVideoAttachment(context, "standalone-resume", 0, ref) { byteArrayOf(1, 2, 3) }
            val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
            val player1 = EphemeralTestFakeMedia3Player(initialPositionMs = 4_200L, durationMs = 10_000L)
            val player2 = EphemeralTestFakeMedia3Player(initialPositionMs = 0L, durationMs = 10_000L)
            val currentFile = mutableStateOf<File?>(file1)
            var latestHandle: VideoResumeHandle? = null

            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    val fallback = remember(contentKey) { VideoResumePositions(capacity = 1) }
                    val file = currentFile.value
                    if (file != null) {
                        val playerKey = videoViewerPlayerKey(file, "standalone-resume", 0, ref)
                        val player = if (file == file1) player1 else player2
                        latestHandle = rememberVideoResumeHandle(player, playerKey, fallback)
                        HoldCacheFileWhileComposed(file, active = true) { currentFile.value = null }
                    }
                }
            }
            composeRule.waitForIdle()
            requireNotNull(latestHandle).restoreInto(player1)

            // ON_STOP retires file1; ON_START clears currentFile, saving 4200ms into fallback before replacing player.
            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.CREATED) }
            composeRule.waitForIdle()
            deferredDeletes.drain()
            assertFalse(file1.exists())

            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.STARTED) }
            composeRule.waitForIdle()
            assertNull(currentFile.value)

            val file2 = materializeVideoAttachment(context, "standalone-resume", 0, ref) { byteArrayOf(1, 2, 3) }
            composeRule.runOnIdle { currentFile.value = file2 }
            composeRule.waitForIdle()

            requireNotNull(latestHandle).restoreInto(player2)
            assertEquals("fallback resume positions must restore 4200ms on replacement", 4_200L, player2.lastSeekMs)
        }

    /** Replaying an ended retired video invokes onReplayEnded; IO errors reload without evicting cache. */
    @Test
    fun endedRetiredVideoReplaysAndHandlesIoErrorWithoutEvictingCache() =
        runTest {
            val player =
                EphemeralTestFakeMedia3Player(
                    initialPositionMs = 10_000L,
                    durationMs = 10_000L,
                    state = Player.STATE_ENDED,
                )
            var replayed = 0
            composeRule.setContent {
                VideoViewerSurface(
                    player = player,
                    controlsVisible = true,
                    onControlsVisibleChange = {},
                    onReplayEnded = { replayed++ },
                    onSeekAfterRetire = {},
                )
            }
            composeRule.onNodeWithTag(VIDEO_VIEWER_PLAY_PAUSE_TAG).performClick()
            composeRule.waitForIdle()
            assertEquals("ended Play tap must trigger ephemeral rematerialization", 1, replayed)

            // Even after Media3 leaves STATE_ENDED for STATE_BUFFERING on a seek, retiredOnEnd stays latched so an IO
            // error reloads the retired ephemeral file without evicting the native encrypted attachment.
            val retiredFile = EphemeralPlaybackStore.allocateFile(context.cacheDir, MediaCacheDirs.VIDEO)
            val ioError =
                PlaybackException(
                    "missing retired ephemeral file",
                    IOException("ENOENT"),
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                )
            var clearedCache = false
            var reloaded = false
            val recoveryJob = mutableStateOf<kotlinx.coroutines.Job?>(null)
            handleVideoViewerPlayerError(
                error = ioError,
                file = retiredFile,
                retiredOnEnd = true,
                playbackInvalidated = false,
                cacheInvalidating = false,
                scope = this,
                playbackRecoveryJob = recoveryJob,
                clearCache = { clearedCache = true },
                onRetiredReload = { reloaded = true },
                onStateChange = { _, _, _ -> },
            )
            assertTrue("IO error on retired ended ephemeral file must trigger reload", reloaded)
            assertFalse("IO error on retired ended ephemeral file must not evict cached attachment", clearedCache)
        }

    /** A fenced load finishing after a brief background retries immediately; otherwise it waits for ON_START. */
    @Test
    fun backgroundFenceRetryRecoversImmediatelyWhenAlreadyForegroundedAndOnStartOtherwise() {
        val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
        lateinit var retry: BackgroundFenceRetry
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                retry = rememberBackgroundFenceRetry("msg-brief-bg", 1uL)
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, retry.retryToken)

        // 1. Slow load throws after user already returned to foreground: bumps retry token immediately.
        setEphemeralPlaybackAppBackgrounded(false)
        composeRule.runOnIdle { retry.onBackgroundFenced() }
        composeRule.waitForIdle()
        assertEquals("already-foregrounded fenced load must retry immediately", 1, retry.retryToken)

        // 2. Load throws while still backgrounded: waits until ON_START.
        setEphemeralPlaybackAppBackgrounded(true)
        composeRule.runOnIdle {
            owner.moveTo(Lifecycle.State.CREATED)
            retry.onBackgroundFenced()
        }
        composeRule.waitForIdle()
        assertEquals(1, retry.retryToken)

        setEphemeralPlaybackAppBackgrounded(false)
        composeRule.runOnIdle { owner.moveTo(Lifecycle.State.STARTED) }
        composeRule.waitForIdle()
        assertEquals("deferred fenced load must retry on next ON_START", 2, retry.retryToken)
    }

    /** A late async background sweep skips new foreground files published after a quick return. */
    @Test
    fun lateAsyncBackgroundSweepPreservesNewForegroundFileWhileDeletingOldFile() =
        runTest {
            val oldRef = ephemeralTestReference("video/mp4", sourceEpoch = 10uL)
            val newRef = ephemeralTestReference("video/mp4", sourceEpoch = 11uL)
            val oldFile = materializeVideoAttachment(context, "old-bg-file", 0, oldRef) { byteArrayOf(1, 2, 3) }

            setEphemeralPlaybackAppBackgrounded(true, context.cacheDir)
            val sweepGeneration = fenceEphemeralPlaybackBackgroundPublications(context.cacheDir)

            // User quickly returns to foreground and materializes a new video before the async IO sweep runs.
            setEphemeralPlaybackAppBackgrounded(false, context.cacheDir)
            val newFile = materializeVideoAttachment(context, "new-fg-file", 0, newRef) { byteArrayOf(4, 5, 6) }

            sweepEphemeralPlaybackPlaintext(
                cacheRoot = context.cacheDir,
                retireHeld = true,
                maxGeneration = sweepGeneration,
                fencePending = false,
            )
            deferredDeletes.drain()

            assertFalse("pre-background file must still be swept", oldFile.exists())
            assertTrue("fresh post-return foreground file must survive late async sweep", newFile.exists())
            assertTrue(EphemeralPlaybackStore.isTrackedFile(newFile))
        }

    /** Swept ephemeral files trigger rematerialization instead of corrupt-cache eviction for both video and voice. */
    @Test
    fun sweptEphemeralPlaybackFilesDoNotEvictEncryptedCache() =
        runTest {
            val videoRef = ephemeralTestReference("video/mp4", sourceEpoch = 12uL)
            val sweptVideo = materializeVideoAttachment(context, "swept-vid", 0, videoRef) { byteArrayOf(1, 2, 3) }
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertFalse(sweptVideo.exists())

            var videoReloads = 0
            val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    HoldCacheFileWhileComposed(sweptVideo, active = true) { videoReloads++ }
                }
            }
            composeRule.waitForIdle()
            assertEquals("atomic video hold miss must signal immediate rematerialization", 1, videoReloads)

            // Direct voice play on a swept ephemeral file returns Superseded (never PrepareFailed/eviction).
            val voiceRef = ephemeralTestReference("audio/mp4", sourceEpoch = 13uL)
            val sweptVoice =
                materializeVoiceAttachmentSource(context, "swept-voice", 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(7, 8, 9))
                }
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Superseded,
                VoicePlaybackController.play("swept-voice#0#13", sweptVoice),
            )
        }

    /** Pausing an actively playing voice note while already backgrounded stops it and deletes its ephemeral file. */
    @Test
    fun pauseWhileAlreadyBackgroundedStopsVoicePlayerAndDeletesEphemeralFile() =
        runTest {
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer() }
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 14uL)
            val voiceFile =
                materializeVoiceAttachmentSource(context, "bg-pause-voice", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(3, 2, 1))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("bg-pause-voice#0#14", voiceFile),
            )

            setEphemeralPlaybackAppBackgrounded(true, context.cacheDir)
            VoicePlaybackController.pause()
            deferredDeletes.drain()

            assertNull("pausing while backgrounded must tear down the player", VoicePlaybackController.state.value.key)
            assertFalse("pausing while backgrounded must delete the ephemeral voice file", voiceFile.exists())
        }

    /** Opening and closing an untracked activity (e.g. widget config) never clears backgrounded voice teardown. */
    @Test
    fun untrackedActivityStartAndStopPreservesBackgroundVoicePauseTeardown() =
        runTest {
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer() }
            val tracked = Activity()
            val untracked = Activity()
            val foreground =
                AppForegroundActivities(
                    tracks = { it === tracked },
                    hostsConversation = { it === tracked },
                    onConversationHostChanged = {},
                    onChanged = { _, fg -> setEphemeralPlaybackAppBackgrounded(!fg, context.cacheDir) },
                )
            foreground.onActivityPostStarted(tracked)

            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 15uL)
            val voiceFile =
                materializeVoiceAttachmentSource(context, "untracked-bg-voice", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(6, 5, 4))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("untracked-bg-voice#0#15", voiceFile),
            )

            // Main activity backgrounds while voice plays; an untracked activity then opens and closes.
            foreground.onActivityPostStopped(tracked)
            foreground.onActivityPostStarted(untracked)
            foreground.onActivityPostStopped(untracked)
            assertTrue("untracked activity must keep backgrounded flag", EphemeralPlaybackStore.isAppBackgrounded())

            VoicePlaybackController.pause()
            deferredDeletes.drain()
            assertNull("pause after untracked activity must stop player", VoicePlaybackController.state.value.key)
            assertFalse("pause after untracked activity must delete voice file", voiceFile.exists())
        }
}
