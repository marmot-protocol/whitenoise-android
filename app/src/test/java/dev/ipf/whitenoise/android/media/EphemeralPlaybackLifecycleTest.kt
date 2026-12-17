package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackPlayer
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

    @Before
    fun setUp() {
        previousExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = Executor(Runnable::run)
        VoicePlaybackController.attach(context)
        VoicePlaybackController.stop()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
    }

    @After
    fun tearDown() {
        VoicePlaybackController.stop()
        restoreDefaultVoicePlayerFactory()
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
            val voiceRef = reference("audio/mp4", sourceEpoch = 42uL, ciphertextSha256 = hash)
            val videoRef = reference("video/mp4", sourceEpoch = 99uL, ciphertextSha256 = hash)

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

    /** Stopping, completing, or replacing voice playback deletes the ephemeral plaintext voice file immediately. */
    @Test
    fun voicePlaybackStopCompletionAndReplacementDeleteEphemeralFiles() =
        runTest {
            val players = mutableListOf<FakeVoicePlayer>()
            installVoicePlayerFactory { _, _ -> FakeVoicePlayer().also(players::add) }

            val firstRef = reference("audio/mp4", sourceEpoch = 1uL)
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
            val voiceRef = reference("audio/mp4", sourceEpoch = 1uL)
            val videoRef = reference("video/mp4", sourceEpoch = 1uL)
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
            val videoRef = reference("video/mp4", sourceEpoch = 1uL)
            val videoFile =
                materializeVideoAttachment(context, "viewer-bg", 0, videoRef) { byteArrayOf(1, 2, 3, 4) }
            val owner = TestLifecycleOwner(Lifecycle.State.RESUMED)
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
            val freshVoice =
                materializeVoiceAttachmentSource(context, "startup-voice", 0, reference("audio/mp4", 1uL, hash)) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            val freshVideo =
                materializeVideoAttachment(context, "startup-video", 0, reference("video/mp4", 2uL, hash)) {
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

    private fun reference(
        mediaType: String,
        sourceEpoch: ULong = 1uL,
        ciphertextSha256: String = "",
    ): MediaAttachmentReferenceFfi =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = ciphertextSha256,
            plaintextSha256 = "",
            nonceHex = "",
            fileName = "media",
            mediaType = mediaType,
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = sourceEpoch,
            dim = null,
            thumbhash = null,
        )

    private fun installVoicePlayerFactory(factory: VoicePlaybackPlayer.Factory) {
        val field = VoicePlaybackController::class.java.getDeclaredField("playerFactory").apply { isAccessible = true }
        field.set(VoicePlaybackController, factory)
    }

    private fun restoreDefaultVoicePlayerFactory() {
        val field = VoicePlaybackController::class.java.getDeclaredField("playerFactory").apply { isAccessible = true }
        field.set(VoicePlaybackController, dev.ipf.whitenoise.android.audio.RawVoicePlaybackPlayer.Factory)
    }

    private class TestLifecycleOwner(
        initial: Lifecycle.State,
    ) : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = initial }
        override val lifecycle: Lifecycle get() = registry

        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    private class FakeVoicePlayer : VoicePlaybackPlayer {
        private var playing = false
        private var onCompletion: ((VoicePlaybackPlayer) -> Unit)? = null

        override val isPlaying: Boolean get() = playing
        override val duration: Int = 5_000
        override val currentPosition: Int = 0

        override fun start() {
            playing = true
        }

        override fun pause() {
            playing = false
        }

        override fun stop() {
            playing = false
        }

        override fun release() {
            playing = false
        }

        override fun seekTo(positionMs: Int) = Unit

        override fun setSpeed(speed: Float) = Unit

        override fun setVolume(
            left: Float,
            right: Float,
        ) = Unit

        override fun setOnCompletionListener(listener: (VoicePlaybackPlayer) -> Unit) {
            onCompletion = listener
        }

        override fun setOnSeekCompleteListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

        override fun setOnErrorListener(listener: (VoicePlaybackPlayer, Int, Int) -> Boolean) = Unit

        fun complete() {
            playing = false
            onCompletion?.invoke(this)
        }
    }
}
