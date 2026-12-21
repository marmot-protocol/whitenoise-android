package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.state.verifiedTestPhoto
import dev.ipf.whitenoise.android.ui.conversation.media.HoldCacheFileWhileComposed
import dev.ipf.whitenoise.android.ui.conversation.media.RetireEphemeralPlaybackFileOnDispose
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVideoAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVoiceAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.sweepStaleSharedMedia
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

/**
 * End-to-end regression suite for #5397: voice and video playback files use randomized metadata-free filenames,
 * delete immediately on playback stop, screen exit, and app backgrounding, and never survive startup sweeps
 * (including legacy metadata-bearing files left by older builds).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EphemeralPlaybackLifecycleTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var previousExecutor: Executor

    /** Installs a synchronous purge executor and clears leftover playback state before each test. */
    @Before
    fun setUp() {
        previousExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = Executor(Runnable::run)
        setEphemeralPlaybackAppBackgrounded(false)
        VoicePlaybackController.attach(context)
        VoicePlaybackController.stop()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
    }

    /** Stops playback, restores the production voice player factory, and sweeps ephemeral files. */
    @After
    fun tearDown() {
        setEphemeralPlaybackAppBackgrounded(false)
        VoicePlaybackController.stop()
        restoreDefaultTestVoicePlayerFactory()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        EphemeralPlaybackStore.forgetUnder(context.cacheDir)
        AttachmentPlaintextCache.purgeOnReleaseExecutor = previousExecutor
    }

    /** Voice and video materialization write randomized filenames with zero message, epoch, or hash metadata. */
    @Test
    fun materializedPlaybackFilesUseRandomizedMetadataFreeFilenames() =
        runTest {
            val messageId = "deadbeef0123456789abcdef"
            val hash = "ab".repeat(32)
            val voiceRef = ephemeralTestReference("audio/mp4", sourceEpoch = 42uL, ciphertextSha256 = hash)
            val videoRef = ephemeralTestReference("video/mp4", sourceEpoch = 99uL, ciphertextSha256 = hash)

            val voiceFirst =
                materializeVoiceAttachmentSource(context, messageId, 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            val videoFirst = materializeVideoAttachment(context, messageId, 1, videoRef) { byteArrayOf(5, 6, 7, 8) }

            assertMetadataFreeEphemeralName(voiceFirst, messageId, 42uL, hash)
            assertMetadataFreeEphemeralName(videoFirst, messageId, 99uL, hash)

            assertTrue(EphemeralPlaybackStore.retireIfTracked(voiceFirst))
            assertTrue(EphemeralPlaybackStore.retireIfTracked(videoFirst))
            assertFalse(voiceFirst.exists())
            assertFalse(videoFirst.exists())

            val voiceSecond =
                materializeVoiceAttachmentSource(context, messageId, 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            val videoSecond = materializeVideoAttachment(context, messageId, 1, videoRef) { byteArrayOf(5, 6, 7, 8) }
            assertNotEquals(
                "each materialization must allocate a fresh random voice name",
                voiceFirst.name,
                voiceSecond.name,
            )
            assertNotEquals(
                "each materialization must allocate a fresh random video name",
                videoFirst.name,
                videoSecond.name,
            )
        }

    /** A received voice note verified by MDK as an MP4 container (MediaRecorder's MPEG-4/AAC output) still plays. */
    @Test
    fun receivedVoiceNoteVerifiedAsMp4ContainerMaterializesForPlayback() =
        runTest {
            val voiceRef = ephemeralTestReference("audio/mp4", sourceEpoch = 7uL, ciphertextSha256 = "cd".repeat(32))
            val verified =
                verifiedTestPhoto().copy(
                    kind = AttachmentKindFfi.MP4,
                    declaredMediaType = "audio/mp4",
                    fileName = "voice.m4a",
                )

            val file =
                materializeVoiceAttachmentSource(context, "received-voice", 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4), verified)
                }

            assertTrue(file.exists())
            assertTrue(EphemeralPlaybackStore.retireIfTracked(file))
        }

    /** Stopping, completing, or replacing voice playback deletes the ephemeral plaintext voice file immediately. */
    @Test
    fun voicePlaybackStopCompletionAndReplacementDeleteEphemeralFiles() =
        runTest {
            val players = mutableListOf<EphemeralTestFakeVoicePlayer>()
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer().also(players::add) }

            val firstRef = ephemeralTestReference("audio/mp4", sourceEpoch = 1uL)
            val firstFile =
                materializeVoiceAttachmentSource(context, "voice-stop", 0, firstRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-stop#0#1", firstFile),
            )
            assertTrue("actively playing file must remain on disk while held", firstFile.exists())

            // Background sweep during active playback must keep the file alive until stop, then delete it on stop.
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            assertTrue("actively playing file survives background sweep until playback stops", firstFile.exists())

            VoicePlaybackController.stop()
            assertFalse("stopping playback must delete the ephemeral voice file immediately", firstFile.exists())
            assertNull(cachedVoiceAttachmentFile(context, "voice-stop", 0, firstRef))

            // Switching to a second clip deletes the first clip's ephemeral file immediately.
            val clipA =
                materializeVoiceAttachmentSource(context, "voice-a", 0, firstRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(4, 5, 6))
                }
            val clipB =
                materializeVoiceAttachmentSource(context, "voice-b", 0, firstRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(7, 8, 9))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-a#0#1", clipA),
            )
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-b#0#1", clipB),
            )
            assertFalse("replacing a clip must delete the previous clip's ephemeral file", clipA.exists())
            assertTrue(clipB.exists())

            // Completing playback deletes clip B's ephemeral file immediately.
            players.last().complete()
            composeRule.waitUntil(5_000L) { !clipB.exists() }
            assertFalse(clipB.exists())
        }

    /** Screen exit deletes unheld ephemeral voice and video files, while active holds defer until release. */
    @Test
    fun screenExitDeletesUnheldEphemeralFilesAndDefersWhileHeld() =
        runTest {
            val voiceRef = ephemeralTestReference("audio/mp4", sourceEpoch = 1uL)
            val videoRef = ephemeralTestReference("video/mp4", sourceEpoch = 1uL)
            val unheldVoice =
                materializeVoiceAttachmentSource(context, "screen-voice", 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            val heldVoice =
                materializeVoiceAttachmentSource(context, "screen-voice-held", 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(4, 5, 6))
                }
            val videoFile =
                materializeVideoAttachment(context, "screen-video", 0, videoRef) { byteArrayOf(7, 8, 9) }

            val showing = mutableStateOf(true)
            composeRule.setContent {
                if (showing.value) {
                    RetireEphemeralPlaybackFileOnDispose(unheldVoice)
                    RetireEphemeralPlaybackFileOnDispose(heldVoice)
                    RetireEphemeralPlaybackFileOnDispose(videoFile)
                }
            }
            composeRule.waitForIdle()
            holdCacheFileInUse(heldVoice)
            try {
                composeRule.runOnIdle { showing.value = false }
                composeRule.waitForIdle()

                assertFalse("leaving the screen must delete unheld voice plaintext", unheldVoice.exists())
                assertFalse("leaving the screen must delete unheld video plaintext", videoFile.exists())
                assertTrue("a held voice file stays alive until its hold ends", heldVoice.exists())
            } finally {
                releaseCacheFileInUse(heldVoice)
            }
            assertFalse("releasing the final hold must delete the retired voice file", heldVoice.exists())
        }

    /** Backgrounding the video viewer deletes its ephemeral file on ON_STOP and signals reload on ON_START. */
    @Test
    fun videoViewerBackgroundStopDeletesEphemeralFileAndSignalsReloadOnResume() =
        runTest {
            val videoRef = ephemeralTestReference("video/mp4", sourceEpoch = 1uL)
            val videoFile =
                materializeVideoAttachment(context, "viewer-bg", 0, videoRef) { byteArrayOf(1, 2, 3, 4) }
            val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
            var reloadSignaled = 0

            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    HoldCacheFileWhileComposed(videoFile) { reloadSignaled++ }
                }
            }
            composeRule.waitForIdle()
            assertTrue("video file stays alive while viewer is in foreground", videoFile.exists())

            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.CREATED) }
            composeRule.waitForIdle()
            assertFalse("ON_STOP must delete the ephemeral video file immediately", videoFile.exists())
            assertNull(cachedVideoAttachmentFile(context, "viewer-bg", 0, videoRef))
            assertEquals(0, reloadSignaled)

            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.STARTED) }
            composeRule.waitForIdle()
            assertEquals("returning to foreground must signal reload", 1, reloadSignaled)
        }

    /** Startup sweep deletes all unheld ephemeral, temp, and legacy metadata-bearing voice/video files at any age. */
    @Test
    fun startupSweepLeavesNoPlaintextOrMetadataBearingVoiceOrVideoFiles() =
        runTest {
            val voiceDir = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
            val videoDir = File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }
            val hash = "cc".repeat(32)
            val voiceRef = ephemeralTestReference("audio/mp4", 1uL, hash)
            val videoRef = ephemeralTestReference("video/mp4", 2uL, hash)
            val freshVoice =
                materializeVoiceAttachmentSource(context, "startup-voice", 0, voiceRef) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            val freshVideo =
                materializeVideoAttachment(context, "startup-video", 0, videoRef) {
                    byteArrayOf(4, 5, 6)
                }
            val legacyVoice =
                File(voiceDir, playbackPlaintextFileName("legacy-msg", 0, 5uL, "m4a", hash))
                    .apply { writeBytes(byteArrayOf(7)) }
            val legacyVideo =
                File(videoDir, playbackPlaintextFileName("legacy-vid", 1, 6uL, "mp4", hash))
                    .apply { writeBytes(byteArrayOf(8)) }
            val orphanTemp = File(videoDir, "ephemeral-deadbeef.bin.cache-1-1.tmp").apply { writeBytes(byteArrayOf(9)) }

            // Even with maxAgeMillis = Long.MAX_VALUE (fresh 0ms files), startup sweep deletes every unheld file.
            sweepStaleSharedMedia(context, maxAgeMillis = Long.MAX_VALUE)

            assertFalse(freshVoice.exists())
            assertFalse(freshVideo.exists())
            assertFalse(legacyVoice.exists())
            assertFalse(legacyVideo.exists())
            assertFalse(orphanTemp.exists())
            assertTrue("voice_attachments must be empty after startup sweep", voiceDir.listFiles().orEmpty().isEmpty())
            assertTrue("video_attachments must be empty after startup sweep", videoDir.listFiles().orEmpty().isEmpty())
        }

    /** Startup sweep deletes 0ms-old untracked files while preserving current-process tracked and held files. */
    @Test
    fun startupSweepDeletesImmediatePreLaunchUntrackedFilesWhilePreservingLiveProcessFiles() =
        runTest {
            val voiceDir = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
            val videoDir = File(context.cacheDir, MediaCacheDirs.VIDEO).apply { mkdirs() }
            // Plant untracked pre-launch files at mtime == now (0ms old) before startup generation rolls.
            val immediateUntrackedVoice = File(voiceDir, "ephemeral-0ms-voice.bin").apply { writeBytes(byteArrayOf(1)) }
            val immediateUntrackedVideo = File(videoDir, "ephemeral-0ms-video.bin").apply { writeBytes(byteArrayOf(2)) }

            val startupGeneration = EphemeralPlaybackStore.beginStartupSweepGeneration()

            // Files created by the current process (tracked at generation > startupGeneration or held) must survive.
            val liveRef = ephemeralTestReference("video/mp4", sourceEpoch = 9uL)
            val liveTrackedVideo =
                materializeVideoAttachment(context, "live-after-startup", 0, liveRef) { byteArrayOf(3, 4, 5) }
            val heldTemp = File(voiceDir, "ephemeral-held-temp.bin").apply { writeBytes(byteArrayOf(6)) }
            AttachmentPlaintextCache.protectPublicationFile(heldTemp)
            try {
                sweepEphemeralPlaybackPlaintext(
                    cacheRoot = context.cacheDir,
                    maxGeneration = startupGeneration,
                    fencePending = false,
                )
                assertFalse("0ms pre-launch untracked voice file must be deleted", immediateUntrackedVoice.exists())
                assertFalse("0ms pre-launch untracked video file must be deleted", immediateUntrackedVideo.exists())
                assertTrue("current-process tracked file must survive startup sweep", liveTrackedVideo.exists())
                assertTrue("current-process held file must survive startup sweep", heldTemp.exists())
            } finally {
                AttachmentPlaintextCache.unprotectPublicationFile(heldTemp)
                heldTemp.delete()
                EphemeralPlaybackStore.retireIfTracked(liveTrackedVideo)
            }
        }

    /** A message purge racing an in-flight ephemeral publication rejects commit and deletes the file. */
    @Test
    fun concurrentPurgeRejectsInFlightEphemeralPublicationCommit() {
        val hash = "dd".repeat(32)
        val slot = EphemeralPlaybackSlot(context.cacheDir, MediaCacheDirs.VOICE, "raced-msg", 0, 1uL, hash)
        val entry = EphemeralPlaybackStore.beginPublication(slot)
        entry.file.parentFile!!.mkdirs()
        entry.file.writeBytes(byteArrayOf(1, 2, 3))

        purgeMessagePlaybackPlaintext(context.cacheDir, setOf("raced-msg"))

        assertFalse(
            "commit must fail once a purge removed the pending entry",
            EphemeralPlaybackStore.commitPublication(entry),
        )
        assertFalse("the raced ephemeral file must not survive on disk", entry.file.exists())
        assertNull(EphemeralPlaybackStore.lookup(slot))
    }

    /** Asserts [file] uses a randomized ephemeral name with no message ID, hash, or epoch leak. */
    private fun assertMetadataFreeEphemeralName(
        file: File,
        messageId: String,
        sourceEpoch: ULong,
        hash: String,
    ) {
        assertTrue("expected randomized ephemeral filename, got ${file.name}", isEphemeralPlaybackFileName(file.name))
        assertFalse("filename must not expose messageId", messageId in file.name)
        assertFalse("filename must not expose ciphertext hash", hash in file.name)
        assertFalse("filename must not match legacy metadata format", parsePlaybackPlaintextName(file.name) != null)
        assertFalse("filename must not encode -epoch-", "-$sourceEpoch-" in file.name)
    }
}
