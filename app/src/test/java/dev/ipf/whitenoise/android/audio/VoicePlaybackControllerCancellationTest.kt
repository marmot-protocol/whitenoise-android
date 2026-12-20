package dev.ipf.whitenoise.android.audio

import android.os.Looper
import dev.ipf.whitenoise.android.media.EphemeralPlaybackEntry
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Ownership of a prepared voice player when its caller is cancelled before adoption (#370). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoicePlaybackControllerCancellationTest {
    /** Restores the shared controller so later fixtures start from an idle player and default factory. */
    @After
    fun tearDown() {
        // A cancelled request must leave the process-wide serializer free for the next play.
        assertFalse("playback serializer still locked", serializerLocked())
        VoicePlaybackController.stop()
        VoicePlaybackController.noisyRoutes = NoisyAudioRouteRegistrar.None
        setControllerField("playerFactory", RawVoicePlaybackPlayer.Factory)
    }

    /** A player prepared just before cancellation is released even though withContext discards it (#370). */
    @Test
    fun cancellationDuringPreparedHandoffReleasesTheUndeliveredPlayer() {
        val routes = attachWithNoisyRoutes()
        val mediaPlayer = PreparedProbePlayer()
        val callerSuspended = CountDownLatch(1)
        setControllerField("playerFactory", heldFactory(callerSuspended) { mediaPlayer })
        val caller = QueuedDispatcher()

        val job = CoroutineScope(caller).launch { VoicePlaybackController.play("new-source", File("voice.amr")) }
        caller.runNext()
        callerSuspended.countDown()
        // The IO block has returned the player and its resume is queued on the held caller.
        caller.awaitQueued()
        job.cancel()
        caller.drain()

        assertTrue(job.isCompleted)
        assertTrue(job.isCancelled)
        assertTrue(mediaPlayer.released)
        assertEquals(0, mediaPlayer.startCount)
        assertNull(controllerField("player"))
        assertEquals(0, routes.listeners)
        assertEquals(VoicePlaybackController.PlaybackState(), VoicePlaybackController.state.value)
    }

    /** Cancellation while the factory is still preparing releases the player once it is returned. */
    @Test
    fun cancellationWhilePreparingReleasesThePlayerWhenPreparationEnds() {
        val routes = attachWithNoisyRoutes()
        val mediaPlayer = PreparedProbePlayer()
        val preparing = CountDownLatch(1)
        val finishPrepare = CountDownLatch(1)
        setControllerField(
            "playerFactory",
            VoicePlaybackPlayer.Factory { _, _ ->
                preparing.countDown()
                finishPrepare.await()
                mediaPlayer
            },
        )
        val caller = QueuedDispatcher()

        val job = CoroutineScope(caller).launch { VoicePlaybackController.play("new-source", File("voice.amr")) }
        caller.runNext()
        preparing.awaitSignal()
        job.cancel()
        finishPrepare.countDown()
        caller.awaitQueued()
        caller.drain()

        assertTrue(job.isCompleted)
        assertTrue(job.isCancelled)
        assertTrue(mediaPlayer.released)
        assertEquals(0, mediaPlayer.startCount)
        assertEquals(0, routes.listeners)
        assertEquals(VoicePlaybackController.PlaybackState(), VoicePlaybackController.state.value)
    }

    /** A cancelled request's late cleanup leaves another session's displayed state alone. */
    @Test
    fun cancelledPrepareLeavesAReplacedSessionStateAlone() {
        attachWithNoisyRoutes()
        val mediaPlayer = PreparedProbePlayer()
        val replacement = VoicePlaybackController.PlaybackState(key = "other", sessionId = Long.MAX_VALUE)
        val callerSuspended = CountDownLatch(1)
        setControllerField(
            "playerFactory",
            heldFactory(callerSuspended) {
                setPlaybackState(replacement)
                mediaPlayer
            },
        )
        val caller = QueuedDispatcher()

        val job = CoroutineScope(caller).launch { VoicePlaybackController.play("new-source", File("voice.amr")) }
        caller.runNext()
        callerSuspended.countDown()
        caller.awaitQueued()
        job.cancel()
        caller.drain()

        assertTrue(job.isCompleted)
        assertTrue(mediaPlayer.released)
        assertSame(replacement, VoicePlaybackController.state.value)
    }

    /** A factory failure still clears the loading state and listener without a player to release. */
    @Test
    fun prepareFailureClearsLoadingStateAndListener() {
        val routes = attachWithNoisyRoutes()
        setControllerField("playerFactory", VoicePlaybackPlayer.Factory { _, _ -> throw IOException("bad clip") })

        val result = runBlocking { VoicePlaybackController.play("new-source", File("voice.amr")) }

        assertEquals(VoicePlaybackController.PlaybackStartResult.PrepareFailed, result)
        assertEquals(0, routes.listeners)
        assertEquals(VoicePlaybackController.PlaybackState(), VoicePlaybackController.state.value)
    }

    /** Deferred autoplay cannot start or displace playback after a newer stop or play advances generation. */
    @Test
    fun staleExpectedGenerationDoesNotStartOrDisplaceActivePlayback() {
        attachWithNoisyRoutes()
        var prepares = 0
        setControllerField(
            "playerFactory",
            VoicePlaybackPlayer.Factory { _, _ ->
                prepares += 1
                PreparedProbePlayer()
            },
        )
        val capturedAtCompletion = VoicePlaybackController.currentPlaybackGeneration()
        VoicePlaybackController.stop()

        val afterStop =
            runBlocking {
                VoicePlaybackController.play(
                    key = "delayed-autoplay",
                    file = File("delayed.amr"),
                    expectedGeneration = capturedAtCompletion,
                )
            }
        assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, afterStop)
        assertEquals(0, prepares)
        assertNull(controllerField("player"))

        val explicit = runBlocking { VoicePlaybackController.play("explicit-user-pick", File("explicit.amr")) }
        assertEquals(VoicePlaybackController.PlaybackStartResult.Started, explicit)
        assertEquals(1, prepares)

        val staleAfterExplicit =
            runBlocking {
                VoicePlaybackController.play(
                    key = "delayed-autoplay-2",
                    file = File("delayed2.amr"),
                    expectedGeneration = capturedAtCompletion,
                )
            }
        assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, staleAfterExplicit)
        assertEquals(1, prepares)
        assertEquals("explicit-user-pick", VoicePlaybackController.state.value.key)
    }

    /** Stale autoplay referencing the same ephemeral file as an active player never retires the active hold. */
    @Test
    fun staleExpectedGenerationForActiveEphemeralFilePreservesActiveHold() {
        attachWithNoisyRoutes()
        setControllerField("playerFactory", VoicePlaybackPlayer.Factory { _, _ -> PreparedProbePlayer() })
        val cacheRoot = RuntimeEnvironment.getApplication().cacheDir
        val slot =
            EphemeralPlaybackSlot(
                cacheRoot = cacheRoot,
                directoryName = "voice_notes",
                messageIdHex = "a".repeat(64),
                attachmentIndex = 0,
                sourceEpoch = 1uL,
            )
        val entry = EphemeralPlaybackStore.beginPublication(slot)
        try {
            entry.file.parentFile?.mkdirs()
            entry.file.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue(EphemeralPlaybackStore.commitPublication(entry))

            val staleGeneration = VoicePlaybackController.currentPlaybackGeneration()
            val started = runBlocking { VoicePlaybackController.play("active-note", entry.file) }
            assertEquals(VoicePlaybackController.PlaybackStartResult.Started, started)

            val superseded =
                runBlocking {
                    VoicePlaybackController.play(
                        key = "active-note",
                        file = entry.file,
                        expectedGeneration = staleGeneration,
                    )
                }
            assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, superseded)
            assertEquals("active-note", VoicePlaybackController.state.value.key)
            assertTrue("active ephemeral file must stay on disk", entry.file.exists())
            assertEquals(entry.file, EphemeralPlaybackStore.lookup(slot))
        } finally {
            VoicePlaybackController.stop()
            EphemeralPlaybackStore.forgetUnder(cacheRoot)
            entry.file.delete()
        }
    }

    /** Manual play queued while autoplay is preparing advances the generation and supersedes autoplay before start. */
    @Test
    fun manualPlayQueuedDuringAutoplayPreparationSupersedesAutoplayBeforeStart() =
        runBlocking {
            attachWithNoisyRoutes()
            val autoplayPlayer = PreparedProbePlayer()
            val manualPlayer = PreparedProbePlayer()
            val autoplayPreparing = CountDownLatch(1)
            val releaseAutoplayPrepare = CountDownLatch(1)
            setControllerField(
                "playerFactory",
                VoicePlaybackPlayer.Factory { _, file ->
                    if (file.name == "autoplay.amr") {
                        autoplayPreparing.countDown()
                        releaseAutoplayPrepare.awaitSignal("autoplay prepare was never released")
                        autoplayPlayer
                    } else {
                        manualPlayer
                    }
                },
            )

            val capturedAtCompletion = VoicePlaybackController.currentPlaybackGeneration()
            val autoplayRequest =
                async(Dispatchers.Default) {
                    VoicePlaybackController.play(
                        key = "autoplay-note",
                        file = File("autoplay.amr"),
                        expectedGeneration = capturedAtCompletion,
                    )
                }
            autoplayPreparing.awaitSignal("autoplay never entered preparation")
            val generationWhileAutoplayPrepares = VoicePlaybackController.currentPlaybackGeneration()

            val manualRequest =
                async(Dispatchers.Default) {
                    VoicePlaybackController.play(
                        key = "manual-note",
                        file = File("manual.amr"),
                    )
                }
            awaitGenerationChange(generationWhileAutoplayPrepares, "manual play never recorded its generation")
            releaseAutoplayPrepare.countDown()

            assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, autoplayRequest.await())
            assertEquals(0, autoplayPlayer.startCount)
            assertTrue("superseded autoplay player must be released", autoplayPlayer.released)

            assertEquals(VoicePlaybackController.PlaybackStartResult.Started, manualRequest.await())
            assertEquals(1, manualPlayer.startCount)
            assertFalse(manualPlayer.released)
            assertEquals("manual-note", VoicePlaybackController.state.value.key)
        }

    /** A stale queued manual play must not retire an ephemeral file still needed by a newer queued play. */
    @Test
    fun staleQueuedManualPlayDoesNotRetireEphemeralFileNeededByNewerPlay() =
        runBlocking {
            attachWithNoisyRoutes()
            val blockerPlayer = PreparedProbePlayer()
            val targetPlayer = PreparedProbePlayer()
            val blockerPreparing = CountDownLatch(1)
            val releaseBlocker = CountDownLatch(1)
            val cacheRoot = RuntimeEnvironment.getApplication().cacheDir
            val slot = EphemeralPlaybackSlot(cacheRoot, "voice_notes", "b".repeat(64), 0, 2uL)
            val entry = EphemeralPlaybackStore.beginPublication(slot)
            try {
                entry.file.parentFile?.mkdirs()
                entry.file.writeBytes(byteArrayOf(5, 6, 7, 8))
                assertTrue(EphemeralPlaybackStore.commitPublication(entry))
                setControllerField(
                    "playerFactory",
                    VoicePlaybackPlayer.Factory { _, file ->
                        if (file.name == "blocker.amr") {
                            blockerPreparing.countDown()
                            releaseBlocker.awaitSignal("blocker prepare was never released")
                            blockerPlayer
                        } else {
                            targetPlayer
                        }
                    },
                )

                val blocker =
                    async(Dispatchers.Default) { VoicePlaybackController.play("blocker", File("blocker.amr")) }
                blockerPreparing.awaitSignal("blocker never entered preparation")
                val genAfterBlocker = VoicePlaybackController.currentPlaybackGeneration()

                val firstTap = async(Dispatchers.Default) { VoicePlaybackController.play("shared-note", entry.file) }
                val genAfterFirst = awaitGenerationChange(genAfterBlocker, "first tap never recorded its generation")

                val secondTap = async(Dispatchers.Default) { VoicePlaybackController.play("shared-note", entry.file) }
                awaitGenerationChange(genAfterFirst, "second tap never recorded its generation")

                releaseBlocker.countDown()
                assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, blocker.await())
                assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, firstTap.await())
                assertEquals(VoicePlaybackController.PlaybackStartResult.Started, secondTap.await())
                assertEquals(1, targetPlayer.startCount)
                assertEquals("shared-note", VoicePlaybackController.state.value.key)
                assertTrue("ephemeral file must survive stale queued request", entry.file.exists())
            } finally {
                VoicePlaybackController.stop()
                EphemeralPlaybackStore.forgetUnder(cacheRoot)
                entry.file.delete()
            }
        }

    /** Previous note completion during manual file validation must not let autoplay cut off the manual selection. */
    @Test
    fun completionDuringManualFileValidationDoesNotLetAutoplayCutOffManualSelection() {
        attachWithNoisyRoutes()
        val previousPlayer = PreparedProbePlayer()
        val manualPlayer = PreparedProbePlayer()
        val autoplayPlayer = PreparedProbePlayer()
        val cacheRoot = RuntimeEnvironment.getApplication().cacheDir
        val entry = publishVoiceEntry(cacheRoot, 'c', 3uL)
        var capturedAutoplayGen: Long? = null
        val unregister =
            VoicePlaybackController.registerCompletionCallback("chat-1") {
                capturedAutoplayGen = VoicePlaybackController.currentPlaybackGeneration()
            }
        try {
            setControllerField(
                "playerFactory",
                VoicePlaybackPlayer.Factory { _, file ->
                    when (file.name) {
                        "previous.amr" -> previousPlayer
                        entry.file.name -> manualPlayer
                        else -> autoplayPlayer
                    }
                },
            )
            assertEquals(
                VoicePlaybackController.PlaybackStartResult.Started,
                runBlocking { VoicePlaybackController.play("previous-note", File("previous.amr"), "chat-1") },
            )
            val beforeManualGen = VoicePlaybackController.currentPlaybackGeneration()
            val serializerMutex = playSerializerMutex()
            runBlocking { serializerMutex.lock() }
            var manualResult: VoicePlaybackController.PlaybackStartResult? = null
            val manualJob =
                CoroutineScope(Dispatchers.Default).launch {
                    manualResult = VoicePlaybackController.play("manual-note", entry.file, ownerKey = "chat-1")
                }
            try {
                val claimed = awaitGenerationChange(beforeManualGen, "manual play must claim a generation first")
                previousPlayer.triggerCompletion()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(claimed, capturedAutoplayGen)
            } finally {
                if (serializerMutex.isLocked) serializerMutex.unlock()
            }
            runBlocking { manualJob.join() }
            assertEquals(VoicePlaybackController.PlaybackStartResult.Started, manualResult)

            val autoplayResult =
                runBlocking {
                    VoicePlaybackController.play("auto", File("auto.amr"), "chat-1", null, capturedAutoplayGen)
                }
            assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, autoplayResult)
            assertEquals(0, autoplayPlayer.startCount)
            assertEquals("manual-note", VoicePlaybackController.state.value.key)
            assertFalse(manualPlayer.released)
        } finally {
            unregister()
            VoicePlaybackController.stop()
            EphemeralPlaybackStore.forgetUnder(cacheRoot)
            entry.file.delete()
        }
    }

    /** A manual tap while autoplay is suspended in IO file validation supersedes autoplay before playLocked. */
    @Test
    fun manualTapDuringAutoplayFileValidationSupersedesAutoplayBeforePlayLocked() =
        runBlocking {
            attachWithNoisyRoutes()
            val manualPlayer = PreparedProbePlayer()
            val autoplayPrepareCalls = AtomicInteger(0)
            val cacheRoot = RuntimeEnvironment.getApplication().cacheDir
            val autoplayEntry = publishVoiceEntry(cacheRoot, 'd', 4uL)
            try {
                withHeldVoiceTrimLock { releaseValidation ->
                    setControllerField(
                        "playerFactory",
                        VoicePlaybackPlayer.Factory { _, file ->
                            if (file.name == autoplayEntry.file.name) {
                                autoplayPrepareCalls.incrementAndGet()
                                PreparedProbePlayer()
                            } else {
                                manualPlayer
                            }
                        },
                    )
                    val initialGen = VoicePlaybackController.currentPlaybackGeneration()
                    val autoplayRequest =
                        async(Dispatchers.Default) {
                            VoicePlaybackController.play(
                                key = "autoplay-note",
                                file = autoplayEntry.file,
                                expectedGeneration = initialGen,
                            )
                        }
                    awaitCondition("autoplay must hold playSerializer during IO validation") { serializerLocked() }
                    val manualRequest =
                        async(Dispatchers.Default) {
                            VoicePlaybackController.play("manual-note", File("manual.amr"))
                        }
                    awaitGenerationChange(initialGen, "manual tap must claim a newer generation")
                    assertEquals(0, autoplayPrepareCalls.get())
                    releaseValidation()

                    assertEquals(VoicePlaybackController.PlaybackStartResult.Superseded, autoplayRequest.await())
                    assertEquals(0, autoplayPrepareCalls.get())
                    assertEquals(VoicePlaybackController.PlaybackStartResult.Started, manualRequest.await())
                    assertEquals(1, manualPlayer.startCount)
                    assertEquals("manual-note", VoicePlaybackController.state.value.key)
                }
            } finally {
                VoicePlaybackController.stop()
                EphemeralPlaybackStore.forgetUnder(cacheRoot)
                autoplayEntry.file.delete()
            }
        }
}

/** Publishes one non-empty committed ephemeral voice file under [cacheRoot] for test playback. */
private fun publishVoiceEntry(
    cacheRoot: File,
    hexChar: Char,
    epoch: ULong,
): EphemeralPlaybackEntry {
    val slot = EphemeralPlaybackSlot(cacheRoot, MediaCacheDirs.VOICE, hexChar.toString().repeat(64), 0, epoch)
    val entry = EphemeralPlaybackStore.beginPublication(slot)
    entry.file.parentFile?.mkdirs()
    entry.file.writeBytes(byteArrayOf(9, 8, 7, 6))
    assertTrue(EphemeralPlaybackStore.commitPublication(entry))
    return entry
}

/** Holds the voice plaintext-cache trim lock on a background thread until [block] releases it. */
private inline fun withHeldVoiceTrimLock(block: (release: () -> Unit) -> Unit) {
    val field =
        Class
            .forName("dev.ipf.whitenoise.android.media.AttachmentPlaintextCacheKt")
            .getDeclaredField("voiceTrimLock")
            .apply { isAccessible = true }
    val trimLock = checkNotNull(field.get(null))
    val lockHeld = CountDownLatch(1)
    val releaseValidation = CountDownLatch(1)
    val holder =
        Thread {
            synchronized(trimLock) {
                lockHeld.countDown()
                releaseValidation.await(5, TimeUnit.SECONDS)
            }
        }.apply { start() }
    try {
        lockHeld.awaitSignal("voice trim lock was never acquired")
        block {
            releaseValidation.countDown()
            holder.join(5_000)
        }
    } finally {
        releaseValidation.countDown()
        holder.join(5_000)
    }
}

/** Spins briefly until [VoicePlaybackController.currentPlaybackGeneration] advances past [previous]. */
private fun awaitGenerationChange(
    previous: Long,
    message: String,
): Long {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (true) {
        val current = VoicePlaybackController.currentPlaybackGeneration()
        if (current != previous) return current
        assertTrue(message, System.nanoTime() < deadline)
        Thread.yield()
    }
}

/** Records release and start calls on a prepared player that never begins playing. */
private class PreparedProbePlayer : VoicePlaybackPlayer {
    var released = false
        private set
    var startCount = 0
        private set

    override val isPlaying: Boolean get() = false
    override val duration: Int get() = 0
    override val currentPosition: Int get() = 0

    override fun start() {
        startCount += 1
    }

    override fun pause() = Unit

    override fun stop() = Unit

    override fun release() {
        released = true
    }

    override fun seekTo(positionMs: Int) = Unit

    override fun setSpeed(speed: Float) = Unit

    override fun setVolume(
        left: Float,
        right: Float,
    ) = Unit

    private var completionListener: ((VoicePlaybackPlayer) -> Unit)? = null

    /** Delivers a completion callback as if the platform media player reached end-of-stream. */
    fun triggerCompletion() {
        completionListener?.invoke(this)
    }

    override fun setOnCompletionListener(listener: (VoicePlaybackPlayer) -> Unit) {
        completionListener = listener
    }

    override fun setOnSeekCompleteListener(listener: (VoicePlaybackPlayer) -> Unit) = Unit

    override fun setOnErrorListener(listener: (VoicePlaybackPlayer, Int, Int) -> Boolean) = Unit
}

/** Attaches the controller with a test headphone route in place of the platform receiver. */
private fun attachWithNoisyRoutes(): FakeNoisyRoutes {
    VoicePlaybackController.attach(RuntimeEnvironment.getApplication())
    return FakeNoisyRoutes().also { VoicePlaybackController.noisyRoutes = it }
}

/** Reads private controller ownership for assertions. */
private fun controllerField(name: String): Any? {
    val field = VoicePlaybackController::class.java.getDeclaredField(name)
    field.isAccessible = true
    return field.get(VoicePlaybackController)
}

/** Sets a controller fixture field before exercising the production boundary. */
private fun setControllerField(
    name: String,
    value: Any?,
) {
    val field = VoicePlaybackController::class.java.getDeclaredField(name)
    field.isAccessible = true
    field.set(VoicePlaybackController, value)
}

/**
 * Returns [player] only after the test releases [callerSuspended]. Without the hold a warm IO
 * thread can finish before the caller suspends, and withContext then continues inline instead
 * of dispatching the resume this fixture needs to intercept.
 */
private fun heldFactory(
    callerSuspended: CountDownLatch,
    player: () -> VoicePlaybackPlayer,
): VoicePlaybackPlayer.Factory =
    VoicePlaybackPlayer.Factory { _, _ ->
        callerSuspended.awaitSignal("caller never suspended")
        player()
    }

/** Returns the controller's play serializer mutex for deterministic lock-boundary tests. */
private fun playSerializerMutex(): Mutex {
    val serializer = checkNotNull(controllerField("playSerializer"))
    val field = serializer.javaClass.getDeclaredField("mutex")
    field.isAccessible = true
    return field.get(serializer) as Mutex
}

/** Reports whether the controller's play serializer is still held. */
private fun serializerLocked(): Boolean = playSerializerMutex().isLocked

/** Publishes a replacement session through the controller state flow. */
@Suppress("UNCHECKED_CAST")
private fun setPlaybackState(state: VoicePlaybackController.PlaybackState) {
    val field = VoicePlaybackController::class.java.getDeclaredField("_state")
    field.isAccessible = true
    (field.get(VoicePlaybackController) as MutableStateFlow<VoicePlaybackController.PlaybackState>).value = state
}

/** Holds caller resumptions until the test drains them, exposing the withContext handoff window. */
private class QueuedDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingDeque<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.put(block)
    }

    /** Waits for the IO handoff to queue the caller's resume. */
    fun awaitQueued() {
        val next =
            checkNotNull(queue.poll(30, TimeUnit.SECONDS)) {
                "caller resume was never dispatched (serializer locked: ${serializerLocked()})"
            }
        queue.putFirst(next)
    }

    /** Runs exactly one queued task, so a resume that lands meanwhile stays held. */
    fun runNext() = checkNotNull(queue.poll()) { "nothing queued" }.run()

    fun drain() {
        while (true) (queue.poll() ?: return).run()
    }
}
