package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.state.shouldStopVoicePlaybackOnRemoval
import dev.ipf.whitenoise.android.ui.conversation.media.EphemeralMaterializationResult
import dev.ipf.whitenoise.android.ui.conversation.media.HoldCacheFileWhileComposed
import dev.ipf.whitenoise.android.ui.conversation.media.RetireEphemeralPlaybackFileOnDispose
import dev.ipf.whitenoise.android.ui.conversation.media.SingleFlight
import dev.ipf.whitenoise.android.ui.conversation.media.acquireLivePlaybackHold
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVideoAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.cachedVoiceAttachmentFile
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVideoAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachmentSource
import dev.ipf.whitenoise.android.ui.conversation.media.withLocalUploadVideoExport
import dev.ipf.whitenoise.android.ui.conversation.media.withTranscriptionAudioLease
import dev.ipf.whitenoise.android.ui.conversation.media.withVoiceSlotWaiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Concurrency, deferred-deletion, and lifecycle hardening regressions for #5397 covering suspended in-flight
 * materializations, background publication fencing, retired held-voice expiry, export-only cleanup, viewer stop/end
 * transitions, overlapping transcription/replay races, and post-completion transcription rematerialization.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EphemeralPlaybackHardeningTest {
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

    /** Clears test hooks, restores the voice player factory, and drains deferred deletions. */
    @After
    fun tearDown() {
        AttachmentCachePublication.commitAwaiterForTests = null
        setEphemeralPlaybackAppBackgrounded(false)
        VoicePlaybackController.stop()
        restoreDefaultTestVoicePlayerFactory()
        sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
        deferredDeletes.drain()
        EphemeralPlaybackStore.forgetUnder(context.cacheDir)
        AttachmentPlaintextCache.purgeOnReleaseExecutor = previousExecutor
    }

    /** Screen exit during a suspended real video materialization retires the late-committed result immediately. */
    @Test
    fun screenDisposalDuringSuspendedVideoMaterializationLeavesNoPlaintext() {
        val ref = ephemeralTestReference("video/mp4", sourceEpoch = 1uL)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val settled = CompletableDeferred<Unit>()
        var show by mutableStateOf(true)

        composeRule.setContent {
            if (show) {
                LaunchedEffect(Unit) {
                    try {
                        materializeVideoAttachment(context, "inflight-exit-vid", 0, ref) {
                            entered.complete(Unit)
                            release.await()
                            byteArrayOf(1, 2, 3, 4)
                        }
                    } finally {
                        settled.complete(Unit)
                    }
                }
            }
        }
        composeRule.waitUntil(WAIT_MS) { entered.isCompleted }
        composeRule.runOnIdle { show = false }
        composeRule.waitForIdle()

        // Complete the suspended resolver after the screen already disposed and wait for SingleFlight to settle.
        release.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { settled.isCompleted }
        deferredDeletes.drain()
        assertNull(cachedVideoAttachmentFile(context, "inflight-exit-vid", 0, ref))
        assertTrue(File(context.cacheDir, MediaCacheDirs.VIDEO).listFiles().orEmpty().isEmpty())
    }

    /** Cancelling one single-flight waiter preserves an active sibling waiter; cancelling all retires the file. */
    @Test
    fun singleFlightPreservesActiveSiblingWaiterAndRetiresWhenAllWaitersCancel() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 2uL)
            val entered = CompletableDeferred<Unit>()
            val secondJoined = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val singleFlight = videoMaterializationsForTests()
            singleFlight.onWaiterJoinedForTests = { _, _ -> secondJoined.complete(Unit) }
            try {
                val first =
                    launch(Dispatchers.Default) {
                        materializeVideoAttachment(context, "shared-waiters", 0, ref) {
                            entered.complete(Unit)
                            release.await()
                            byteArrayOf(9, 8, 7, 6)
                        }
                    }
                entered.await()
                val second =
                    async(Dispatchers.Default) {
                        materializeVideoAttachment(context, "shared-waiters", 0, ref) {
                            error("sibling waiter must coalesce with the active single-flight")
                        }
                    }
                secondJoined.await()
                first.cancel()
                release.complete(Unit)

                val adopted = second.await()
                deferredDeletes.drain()
                assertTrue("active sibling waiter must retain the published file", adopted.exists())
                assertEquals(adopted, cachedVideoAttachmentFile(context, "shared-waiters", 0, ref))
                EphemeralPlaybackStore.retireIfTracked(adopted)
                deferredDeletes.drain()
                assertFalse(adopted.exists())
            } finally {
                singleFlight.onWaiterJoinedForTests = null
            }
        }

    /** Background sweep while waiting for source bytes fences and rejects the late publication. */
    @Test
    fun backgroundSweepFencesPendingPublicationWaitingOnSource() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 3uL)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val job =
                async(Dispatchers.Default) {
                    runCatching {
                        materializeVideoAttachment(context, "bg-source-wait", 0, ref) {
                            entered.complete(Unit)
                            release.await()
                            byteArrayOf(4, 3, 2, 1)
                        }
                    }
                }
            entered.await()
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            release.complete(Unit)

            val outcome = job.await()
            deferredDeletes.drain()
            assertTrue("late publication after background sweep must fail", outcome.isFailure)
            assertNull(cachedVideoAttachmentFile(context, "bg-source-wait", 0, ref))
            assertTrue(File(context.cacheDir, MediaCacheDirs.VIDEO).listFiles().orEmpty().isEmpty())
        }

    /** Background sweep during temp-file staging prevents rename to final path and leaves no plaintext on disk. */
    @Test
    fun backgroundSweepDuringTempFileStageRejectsRenameAndLeavesNoPlaintext() =
        runTest {
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 4uL)
            val atTempStage = CountDownLatch(1)
            val releaseRename = CountDownLatch(1)
            AttachmentCachePublication.commitAwaiterForTests = {
                atTempStage.countDown()
                assertTrue(releaseRename.await(5, TimeUnit.SECONDS))
            }

            val result = CompletableDeferred<Result<File>>()
            val publisher =
                thread {
                    result.complete(
                        runCatching {
                            kotlinx.coroutines.runBlocking {
                                materializeVoiceAttachmentSource(context, "bg-temp-stage", 0, ref) {
                                    AttachmentPlaintext.Bytes(byteArrayOf(5, 6, 7, 8))
                                }
                            }
                        },
                    )
                }
            assertTrue(atTempStage.await(5, TimeUnit.SECONDS))
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            releaseRename.countDown()
            publisher.join(5_000L)
            deferredDeletes.drain()

            assertTrue("publication raced by background sweep at temp stage must be rejected", result.await().isFailure)
            assertNull(cachedVoiceAttachmentFile(context, "bg-temp-stage", 0, ref))
            assertTrue(File(context.cacheDir, MediaCacheDirs.VOICE).listFiles().orEmpty().isEmpty())
        }

    /** Hash-only closed-conversation retention sweep still identifies and stops a retired, held voice player. */
    @Test
    fun hashOnlyExpirySweepStopsRetiredHeldVoicePlayer() =
        runTest {
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer() }
            val hash = "ee".repeat(32)
            val messageId = "expiring-voice-msg"
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 5uL, ciphertextSha256 = hash)
            val voiceFile =
                materializeVoiceAttachmentSource(context, messageId, 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            val source = VoicePlaybackSource("acct-1", "group-1", messageId, "Chat")
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("$messageId#0#5", voiceFile, source = source),
            )

            // Leaving the chat and backgrounding both retire the file while active background playback holds it.
            assertTrue(EphemeralPlaybackStore.retireIfTracked(voiceFile))
            sweepEphemeralPlaybackPlaintext(context.cacheDir, retireHeld = true)
            deferredDeletes.drain()
            assertNull(
                "retired file must leave reusable lookup immediately",
                cachedVoiceAttachmentFile(context, messageId, 0, ref),
            )
            assertTrue("active playback hold keeps the file until expiry stops it", voiceFile.exists())

            // Closed-conversation retention sweep supplies ONLY the expired ciphertext hash.
            val purged = purgeMessagePlaybackPlaintext(context.cacheDir, emptySet(), setOf(hash))
            assertEquals(setOf(messageId), purged.map { it.messageIdHex }.toSet())
            assertTrue(
                shouldStopVoicePlaybackOnRemoval(
                    VoicePlaybackController.state.value.source,
                    "acct-1",
                    "group-1",
                    purged.map { it.messageIdHex }.toSet(),
                ),
            )
            VoicePlaybackController.stop()
            deferredDeletes.drain()
            assertFalse("stopping expired player must delete the retired voice file", voiceFile.exists())
        }

    /**
     * Export-only local upload materialization deletes its temp copy on success, failure, and cancel without hurting
     * active viewers.
     */
    @Test
    fun localUploadVideoExportCleansUpUnownedCopyAndPreservesExistingViewerFile() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 0uL)
            val payload = byteArrayOf(10, 20, 30, 40)
            val videoDir = File(context.cacheDir, MediaCacheDirs.VIDEO)

            // 1. Export without any mounted viewer leaves zero files on success.
            val exported =
                withLocalUploadVideoExport(
                    context = context,
                    cachedPlaybackFile = null,
                    reference = ref,
                    lookup = { null },
                    acquireSource = { AttachmentPlaintext.Bytes(payload) },
                ) { it.file.readBytes() }
            deferredDeletes.drain()
            assertArrayEquals(payload, exported)
            assertTrue("export-only temp file must be deleted on success", videoDir.listFiles().orEmpty().isEmpty())

            // 2. Failure during export still deletes the temp file.
            val failed =
                runCatching {
                    withLocalUploadVideoExport(
                        context = context,
                        cachedPlaybackFile = null,
                        reference = ref,
                        lookup = { null },
                        acquireSource = { AttachmentPlaintext.Bytes(payload) },
                    ) { throw IOException("export failed") }
                }
            deferredDeletes.drain()
            assertTrue(failed.isFailure)
            assertTrue("export-only temp file must be deleted on failure", videoDir.listFiles().orEmpty().isEmpty())

            // 3. Cancellation during export still deletes the temp file.
            val cancelled =
                runCatching {
                    withLocalUploadVideoExport(
                        context = context,
                        cachedPlaybackFile = null,
                        reference = ref,
                        lookup = { null },
                        acquireSource = { AttachmentPlaintext.Bytes(payload) },
                    ) { throw CancellationException("export cancelled") }
                }
            deferredDeletes.drain()
            assertTrue(cancelled.exceptionOrNull() is CancellationException)
            assertTrue("export-only temp file must be deleted on cancel", videoDir.listFiles().orEmpty().isEmpty())

            // 4. Export when an active viewer already owns a live file preserves that viewer file.
            val viewerFile = materializeVideoAttachment(context, "viewer-owned", 0, ref) { payload }
            withLocalUploadVideoExport(
                context = context,
                cachedPlaybackFile = viewerFile,
                reference = ref,
                lookup = { null },
                acquireSource = { error("must reuse existing live playback file") },
            ) { assertEquals(viewerFile, it.file) }
            deferredDeletes.drain()
            assertTrue("existing viewer file must remain alive after export", viewerFile.exists())
            assertTrue(EphemeralPlaybackStore.isTrackedFile(viewerFile))
        }

    /** Viewer signals reload on ON_START after row disposal + ON_STOP. */
    @Test
    fun viewerSignalsReloadAfterRowDisposalAndBackground() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 6uL)
            val videoFile = materializeVideoAttachment(context, "row-disposed-viewer", 0, ref) { byteArrayOf(1, 2, 3) }
            val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
            var showRow by mutableStateOf(true)
            var reloadSignals = 0

            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    if (showRow) RetireEphemeralPlaybackFileOnDispose(videoFile)
                    HoldCacheFileWhileComposed(videoFile, active = true) { reloadSignals++ }
                }
            }
            composeRule.waitForIdle()
            assertTrue(videoFile.exists())

            // Row disposes first (removes live store entry while viewer hold keeps file alive).
            composeRule.runOnIdle { showRow = false }
            composeRule.waitForIdle()
            deferredDeletes.drain()
            assertFalse("row disposal removed live entry", EphemeralPlaybackStore.isTrackedFile(videoFile))
            assertTrue("viewer hold still protects the file", videoFile.exists())

            // Backgrounding releases the viewer hold and schedules deletion; foreground return must signal reload.
            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.CREATED) }
            composeRule.waitForIdle()
            deferredDeletes.drain()
            assertFalse("ON_STOP must delete the ephemeral file", videoFile.exists())
            assertEquals(0, reloadSignals)

            composeRule.runOnIdle { owner.moveTo(Lifecycle.State.STARTED) }
            composeRule.waitForIdle()
            assertEquals("ON_START must signal reload even when row already retired entry", 1, reloadSignals)
        }

    /** Setting HoldCacheFileWhileComposed active=false (ended or off-current page) retires the file immediately. */
    @Test
    fun inactiveOrEndedViewerRetiresEphemeralFileImmediately() =
        runTest {
            val ref = ephemeralTestReference("video/mp4", sourceEpoch = 6uL)
            val owner = EphemeralTestLifecycleOwner(Lifecycle.State.RESUMED)
            val endedFile = materializeVideoAttachment(context, "ended-viewer", 0, ref) { byteArrayOf(4, 5, 6) }
            var endedActive by mutableStateOf(true)
            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    HoldCacheFileWhileComposed(endedFile, active = endedActive)
                }
            }
            composeRule.waitForIdle()
            assertTrue(endedFile.exists())
            composeRule.runOnIdle { endedActive = false }
            composeRule.waitForIdle()
            deferredDeletes.drain()
            assertFalse("inactive/ended viewer must retire and delete its file immediately", endedFile.exists())
        }

    /**
     * Overlapping transcription, completion, and immediate replay with deferred deletion never loses the active
     * replay's file.
     */
    @Test
    fun overlappingTranscriptionCompletionAndReplayWithDeferredDeletionRetainsActiveHold() =
        runTest {
            val players = mutableListOf<EphemeralTestFakeVoicePlayer>()
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer().also(players::add) }
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 7uL)
            val file1 =
                materializeVoiceAttachmentSource(context, "voice-overlap", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-overlap#0#7", file1),
            )
            // Transcription holds file1 while playback completes and retires file1.
            holdCacheFileInUse(file1)
            players.last().complete()
            composeRule.waitUntil(WAIT_MS) { !EphemeralPlaybackStore.isTrackedFile(file1) }
            deferredDeletes.drain()
            assertTrue("transcription hold keeps retired file1 physically present", file1.exists())

            // Live playback hold acquisition refuses retired file1, forcing rematerialization on bubble replay.
            assertNull("retired file1 must not grant a live playback hold", acquireLivePlaybackHold(file1))

            // Even if a direct caller starts playback on still-held retired file1, the controller acquires a hold.
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-overlap#0#7", file1),
            )
            releaseCacheFileInUse(file1)
            deferredDeletes.drain()
            assertTrue("active replay hold must protect file1 after transcription releases", file1.exists())

            VoicePlaybackController.stop()
            deferredDeletes.drain()
            assertFalse("stopping replay deletes file1 once deferred queue drains", file1.exists())
        }

    /**
     * Post-completion transcription rematerializes locally available audio under a transcription lease and retires it
     * on exit.
     */
    @Test
    fun transcriptionAfterVoiceCompletionRematerializesAndRetiresOnFinishAndCancel() =
        runTest {
            val players = mutableListOf<EphemeralTestFakeVoicePlayer>()
            installTestVoicePlayerFactory { _, _ -> EphemeralTestFakeVoicePlayer().also(players::add) }
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 8uL)
            val voiceDir = File(context.cacheDir, MediaCacheDirs.VOICE)
            val playedFile =
                materializeVoiceAttachmentSource(context, "voice-transcribe", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                }
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                VoicePlaybackController.play("voice-transcribe#0#8", playedFile),
            )
            players.last().complete()
            composeRule.waitUntil(WAIT_MS) {
                deferredDeletes.drain()
                !playedFile.exists()
            }

            val rematerializeNew: suspend () -> EphemeralMaterializationResult = {
                EphemeralMaterializationResult(
                    file =
                        materializeVoiceAttachmentSource(context, "voice-transcribe", 0, ref) {
                            AttachmentPlaintext.Bytes(byteArrayOf(1, 2, 3, 4))
                        },
                    newlyPublished = true,
                )
            }

            // 1. Transcription after completion rematerializes a fresh copy and deletes it on finish.
            var transcribedFile: File? = null
            val text =
                withTranscriptionAudioLease(file = playedFile, rematerialize = rematerializeNew) { leased ->
                    transcribedFile = leased
                    assertNotNull(leased)
                    assertNotEquals(playedFile.name, requireNotNull(leased).name)
                    assertTrue(leased.exists())
                    "hello world"
                }
            deferredDeletes.drain()
            assertEquals("hello world", text)
            assertFalse("transcription-created copy must delete on finish", requireNotNull(transcribedFile).exists())
            assertTrue(voiceDir.listFiles().orEmpty().isEmpty())

            // 2. Cancellation during transcription also deletes the transcription-created copy.
            var cancelledFile: File? = null
            val cancelled =
                runCatching {
                    withTranscriptionAudioLease(file = playedFile, rematerialize = rematerializeNew) { leased ->
                        cancelledFile = leased
                        assertTrue(requireNotNull(leased).exists())
                        throw CancellationException("user toggled off")
                    }
                }
            deferredDeletes.drain()
            assertTrue(cancelled.exceptionOrNull() is CancellationException)
            assertFalse("transcription-created copy must delete on cancel", requireNotNull(cancelledFile).exists())
            assertTrue(voiceDir.listFiles().orEmpty().isEmpty())
        }

    /** Reusing an already-live file via rematerialize must release its transcription hold without retiring it. */
    @Test
    fun transcriptionReusingLiveFileViaRematerializeDoesNotRetireSharedFile() =
        runTest {
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 9uL)
            val sharedLive =
                materializeVoiceAttachmentSource(context, "shared-transcribe", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(7, 8, 9))
                }
            val result =
                withTranscriptionAudioLease(
                    file = null,
                    rematerialize = { EphemeralMaterializationResult(sharedLive, newlyPublished = false) },
                ) { leased ->
                    assertEquals(sharedLive, leased)
                    "shared ok"
                }
            deferredDeletes.drain()
            assertEquals("shared ok", result)
            assertTrue(
                "shared live file must stay tracked after transcription",
                EphemeralPlaybackStore.isTrackedFile(sharedLive),
            )
            assertTrue("shared live file must stay on disk for its owning surface", sharedLive.exists())
        }

    /** Cancelling sibling waiter B after waiter A already adopted the slot must not retire A's file. */
    @Test
    fun voiceSlotWaiterPreservesAdoptedFileWhenSiblingCancelsAfterAdoption() =
        runTest {
            val ref = ephemeralTestReference("audio/mp4", sourceEpoch = 10uL)
            val slot = EphemeralPlaybackSlot(context.cacheDir, MediaCacheDirs.VOICE, "slot-waiter", 0, 10uL)
            val published =
                materializeVoiceAttachmentSource(context, "slot-waiter", 0, ref) {
                    AttachmentPlaintext.Bytes(byteArrayOf(4, 5, 6))
                }
            val waiterBEntered = CompletableDeferred<Unit>()
            val never = CompletableDeferred<Unit>()
            val waiterB =
                launch(Dispatchers.Default) {
                    withVoiceSlotWaiter(slot) {
                        waiterBEntered.complete(Unit)
                        never.await()
                    }
                }
            waiterBEntered.await()
            val adopted = withVoiceSlotWaiter(slot) { published }
            assertEquals(published, adopted)
            waiterB.cancelAndJoin()
            deferredDeletes.drain()
            assertTrue(
                "sibling cancel after adoption must keep file tracked",
                EphemeralPlaybackStore.isTrackedFile(published),
            )
            assertTrue("sibling cancel after adoption must keep file on disk", published.exists())
        }

    /** Reflects the package-private video `SingleFlight` coordinator for deterministic join hooks. */
    @Suppress("UNCHECKED_CAST")
    private fun videoMaterializationsForTests(): SingleFlight<String, *> {
        val clazz = Class.forName("dev.ipf.whitenoise.android.ui.conversation.media.MediaVideoCacheKt")
        val field = clazz.getDeclaredField("videoMaterializations").apply { isAccessible = true }
        return field.get(null) as SingleFlight<String, *>
    }

    private companion object {
        const val WAIT_MS = 5_000L
    }
}
