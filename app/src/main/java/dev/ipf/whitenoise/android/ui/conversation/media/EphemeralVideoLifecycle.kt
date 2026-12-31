package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackBackgroundFencedException
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.media.scheduleDeleteCacheFileNowOrOnRelease
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.attachmentTransferSlotKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Cancels an in-flight playback recovery job on composition disposal or lifecycle `ON_STOP`. */
@Composable
internal fun cancelJobOnStopOrDisposeEffect(jobState: MutableState<Job?>) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(jobState, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) jobState.value?.cancel()
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            jobState.value?.cancel()
        }
    }
}

/**
 * True when a video whose ephemeral playback copy was retired still has local encrypted or retained bytes on the
 * device, so a Play tap can reopen the viewer in one tap rather than falling back to a remote download interaction.
 */
internal suspend fun hasLocalVideoForReopen(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    retainedPlaintextOnEntry: Boolean,
): Boolean =
    retainedPlaintextOnEntry ||
        controller.hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)

/**
 * Routes a Play tap after off-main revalidation: opens immediately when the playback copy is valid OR when the
 * underlying attachment is still locally available (for one-tap rematerialization in the viewer), and reserves the
 * download-only interaction for genuinely remote or evicted media.
 */
@Suppress("LongParameterList")
internal suspend fun reopenOrDownloadVideo(
    playableFile: File?,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    retainedPlaintextOnEntry: Boolean,
    onOpen: (File?) -> Unit,
    onRemoteMissing: () -> Unit,
) {
    if (playableFile != null) {
        onOpen(playableFile)
        return
    }
    if (hasLocalVideoForReopen(controller, messageIdHex, attachmentIndex, retainedPlaintextOnEntry)) {
        onOpen(null)
    } else {
        onRemoteMissing()
    }
}

/**
 * True when this tile already has locally cached encrypted bytes plus a cached poster and a positive duration, so
 * scroll-in can render Play immediately without decrypting an ephemeral file until tapped. A poster smaller than the
 * tile's decode size still counts: copying a whole clip only to sharpen its pre-play picture costs more than it
 * gives, for example when a clip first seen in a small Shared media tile opens in a larger chat bubble (#5974).
 */
internal fun VideoTileState.canDeferCachedMaterialization(
    localFile: File?,
    cachedPlaintextOnEntry: Boolean,
): Boolean = localFile == null && cachedPlaintextOnEntry && !failed && posterBitmap != null && durationMs > 0L

/**
 * Runs lifecycle-gated, serialized video materialization in the foreground only, retiring any non-SingleFlight result
 * if cancellation lands before adoption.
 */
@Composable
internal fun videoMaterializationEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    cachedPlaintextOnEntry: Boolean,
    deferLocalMaterialization: Boolean = false,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val backgroundRetry = rememberBackgroundFenceRetry(binding.pillKey, binding.epoch)
    val materializationIntent = intentState.value
    LaunchedEffect(
        binding.controller,
        binding.appState.runtimeGeneration,
        binding.pillKey,
        binding.epoch,
        binding.reference.ciphertextSha256,
        materializationIntent,
        cachedPlaintextOnEntry,
        deferLocalMaterialization,
        state.reloadToken,
        lifecycleStarted,
        backgroundRetry.retryToken,
    ) {
        val readyToLoad =
            lifecycleStarted &&
                binding.cacheAvailability.file.value == null &&
                materializationIntent.shouldMaterialize
        if (!readyToLoad || deferLocalMaterialization) return@LaunchedEffect
        runVideoTileMaterialization(context, binding, state, intentState, materializationIntent, backgroundRetry)
    }
}

/** Reconciles video policy blocks with local availability/cancel and re-admits once per newer allowing revision. */
@Suppress("LongParameterList")
@Composable
internal fun videoPermissionRecoveryEffect(
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    policyAllowsMaterialization: Boolean,
    hasLocal: Boolean,
    cancelledByReader: Boolean,
) {
    val accountRef = binding.controller.boundAccountRef ?: binding.appState.activeAccountRef
    val allowingRevision = rememberAppliedAllowingRevision(binding.appState, accountRef, MediaAutoDownloadType.Video)
    val intent = intentState.value
    val wasLocal = remember(state) { mutableStateOf(hasLocal) }
    LaunchedEffect(state, hasLocal, cancelledByReader, intent, state.failed) {
        val becameLocal = binding.materializeAutomatically && hasLocal && !wasLocal.value
        wasLocal.value = hasLocal
        if (hasLocal || cancelledByReader) state.clearPolicyBlock()
        if (becameLocal && intent == AttachmentMaterializationIntent.Idle && !state.failed) {
            intentState.value = intent.withPolicyAllowed(true)
            state.reloadToken++
        }
    }
    LaunchedEffect(
        binding.controller,
        binding.pillKey,
        intent,
        allowingRevision,
        policyAllowsMaterialization,
        state.failed,
        state.lastPolicyRefusal,
    ) {
        if (intent == AttachmentMaterializationIntent.Interactive || state.failed) {
            state.clearPolicyBlock()
        }
        val shouldReAdmit =
            state.lastPolicyRefusal?.shouldReAdmit(intent, policyAllowsMaterialization, state.failed, allowingRevision)
        if (shouldReAdmit == true) {
            state.clearPolicyBlock()
            intentState.value = intent.withPolicyAllowed(true)
            state.reloadToken++
        }
    }
}

/** Runs serialized tile video materialization and maps cancellation, background fences, and errors. */
@Suppress("LongParameterList", "SuspendFunSwallowedCancellation") // Rethrows real cancellation.
private suspend fun runVideoTileMaterialization(
    context: Context,
    binding: VideoTileBinding,
    state: VideoTileState,
    intentState: MutableState<AttachmentMaterializationIntent>,
    materializationIntent: AttachmentMaterializationIntent,
    backgroundRetry: BackgroundFenceRetry,
) {
    val run = ++state.loadingRun
    val accountRef = binding.controller.boundAccountRef ?: binding.appState.activeAccountRef
    val permissions = binding.appState.attachmentPermissionRefresh.permissions
    val startRevision = accountRef?.let(permissions::appliedRevision)
    state.loading = true
    try {
        val f =
            state.materializationLock.withLock {
                binding.videoFileResolver(
                    context,
                    binding.controller,
                    binding.messageIdHex,
                    binding.attachmentIndex,
                    binding.reference,
                    binding.mine,
                    materializationIntent.priority,
                )
            }
        if (!currentCoroutineContext().isActive) {
            EphemeralPlaybackStore.retireIfUnadopted(f)
            currentCoroutineContext().ensureActive()
        }
        backgroundRetry.onSucceeded()
        binding.cacheAvailability.file.value = f
        state.clearPolicyBlock()
        state.failed = false
    } catch (cancelled: CancellationException) {
        intentState.value = intentState.value.afterProducerCancellation(cancelled)
    } catch (_: EphemeralPlaybackBackgroundFencedException) {
        backgroundRetry.onBackgroundFenced()
    } catch (
        @Suppress("TooGenericExceptionCaught") error: Throwable,
    ) {
        currentCoroutineContext().ensureActive()
        intentState.value =
            materializationIntent.afterMaterializationFailure(
                cause = error,
                onPolicyBlocked = { reason ->
                    val slotKey = attachmentTransferSlotKey(binding.messageIdHex, binding.attachmentIndex)
                    binding.controller.attachmentTransfers.supersedeNativeOutcomeRead(slotKey)
                    state.recordPolicyBlock(reason)
                    state.lastPolicyRefusal = error.automaticRefusalMarker(startRevision)
                },
                currentIntent = intentState.value,
            ) { cause ->
                val tag = if (binding.gridTile) "MediaVideoGridTile" else "MediaVideoBubble"
                val message =
                    if (binding.gridTile) "video_tile_auto_materialize_failed" else "video_auto_materialize_failed"
                Log.w(tag, message)
                state.markFailed(cause)
            }
    } finally {
        if (state.loadingRun == run) state.loading = false
    }
}

/**
 * Coordinates automatic recovery when an ephemeral publication is fenced by backgrounding: retries immediately if the
 * app has already returned to foreground (brief background spanning a slow load), otherwise defers until `ON_START`.
 */
internal class BackgroundFenceRetry(
    private val lifecycle: Lifecycle,
    private val fenced: MutableState<Boolean>,
    private val token: MutableIntState,
) {
    /** Monotonic retry key for `LaunchedEffect`. */
    val retryToken: Int get() = token.intValue

    /** Clears pending retry state after a foreground load succeeds. */
    fun onSucceeded() {
        fenced.value = false
    }

    /** Retries immediately when already foregrounded, otherwise defers until the next `ON_START`. */
    fun onBackgroundFenced() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !EphemeralPlaybackStore.isAppBackgrounded()) {
            fenced.value = false
            token.intValue++
        } else {
            fenced.value = true
        }
    }
}

/** Remembers a [BackgroundFenceRetry] tied to the current composition lifecycle. */
@Composable
internal fun rememberBackgroundFenceRetry(
    key1: Any,
    key2: Any = Unit,
): BackgroundFenceRetry {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val fenced = remember(key1, key2) { mutableStateOf(false) }
    val token = remember(key1, key2) { mutableIntStateOf(0) }
    DisposableEffect(lifecycle, key1, key2, fenced, token) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START && fenced.value) {
                    fenced.value = false
                    token.intValue++
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return remember(lifecycle, fenced, token) { BackgroundFenceRetry(lifecycle, fenced, token) }
}

/** Result of resolving one video viewer page file. */
internal sealed interface VideoViewerFileOutcome {
    /** File materialized and ready for playback. */
    data class Ready(
        val file: File,
    ) : VideoViewerFileOutcome

    /** Deferred because the app entered background; retry automatically on next foreground start. */
    data object BackgroundFenced : VideoViewerFileOutcome

    /** Resolution failed for a non-background reason; surface explicit Retry. */
    data object Failed : VideoViewerFileOutcome
}

/**
 * Resolves a [VideoViewerPage]'s playback file only while started, treating background-fenced publications as an
 * automatic retry on the next `ON_START` rather than a persistent load failure.
 */
@Suppress("LongParameterList")
@Composable
internal fun videoViewerMaterializationEffect(
    contentKey: VideoAttachmentContentKey,
    sourceEpoch: ULong,
    isCurrent: Boolean,
    reloadToken: Int,
    playbackInvalidated: Boolean,
    localFileState: MutableState<File?>,
    videoFileResolver: VideoViewerFileResolver,
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    onLoadFailedChanged: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val backgroundRetry = rememberBackgroundFenceRetry(contentKey)
    LaunchedEffect(
        contentKey,
        sourceEpoch,
        isCurrent,
        reloadToken,
        localFileState.value,
        lifecycleStarted,
        backgroundRetry.retryToken,
    ) {
        if (!lifecycleStarted || !shouldLoadVideoViewerFile(isCurrent, localFileState.value, playbackInvalidated)) {
            return@LaunchedEffect
        }
        onLoadFailedChanged(false)
        when (
            val outcome =
                resolveVideoViewerFileOutcome(
                    videoFileResolver,
                    context,
                    controller,
                    messageIdHex,
                    attachmentIndex,
                    reference,
                    mine,
                )
        ) {
            is VideoViewerFileOutcome.Ready -> {
                if (!currentCoroutineContext().isActive) {
                    EphemeralPlaybackStore.retireIfUnadopted(outcome.file)
                    currentCoroutineContext().ensureActive()
                }
                backgroundRetry.onSucceeded()
                localFileState.value = outcome.file
            }
            VideoViewerFileOutcome.BackgroundFenced -> backgroundRetry.onBackgroundFenced()
            VideoViewerFileOutcome.Failed -> onLoadFailedChanged(true)
        }
    }
}

/** Resolves a viewer video file into a ready, background-fenced, or failed outcome. */
@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun resolveVideoViewerFileOutcome(
    videoFileResolver: VideoViewerFileResolver,
    context: Context,
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): VideoViewerFileOutcome =
    try {
        VideoViewerFileOutcome.Ready(
            videoFileResolver(
                context,
                controller,
                messageIdHex,
                attachmentIndex,
                reference,
                mine,
                AttachmentDownloadPriority.Interactive,
            ),
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: EphemeralPlaybackBackgroundFencedException) {
        VideoViewerFileOutcome.BackgroundFenced
    } catch (
        @Suppress("SwallowedException") _: Throwable,
    ) {
        Log.w("VideoViewerPage", "video_materialize_failed")
        VideoViewerFileOutcome.Failed
    }

/** Tracks one viewer file's cache hold and ephemeral retirement state across lifecycle and playback transitions. */
internal class EphemeralViewerFileHolder(
    private val file: File,
) {
    private val ephemeral: Boolean =
        isEphemeralPlaybackFileName(file.name) || EphemeralPlaybackStore.isKnownFile(file)
    private var holding = false
    private var retired = false
    private var retiredOnStop = false
    private var reloadSignaled = false

    /** Atomically acquires a hold on [file]; signals [onReload] at most once if already swept before holding. */
    fun acquireOrSignalReload(onReload: () -> Unit) {
        if (holding) return
        val acquired =
            !retired &&
                if (ephemeral) {
                    EphemeralPlaybackStore.tryAcquireLiveHold(file)
                } else {
                    holdCacheFileInUse(file)
                    true
                }
        holding = acquired
        if (!acquired) {
            retired = true
            if (!reloadSignaled) {
                reloadSignaled = true
                onReload()
            }
        }
    }

    /** Retires the ephemeral copy and releases any active hold, deleting once the last hold drops. */
    fun releaseAndRetire(): Boolean {
        val tracked = EphemeralPlaybackStore.retireIfTracked(file)
        if (holding) {
            AttachmentPlaintextCache.unprotectPublicationFile(file, deleteOnLastRelease = ephemeral || tracked)
            holding = false
        } else if (ephemeral) {
            scheduleDeleteCacheFileNowOrOnRelease(file)
        }
        if (ephemeral || tracked) retired = true
        return ephemeral || tracked
    }

    /** Handles `ON_STOP`, marking [retiredOnStop] when an active ephemeral copy was retired. */
    fun onStop(wasActive: Boolean) {
        val didRetire = releaseAndRetire()
        if (wasActive && didRetire) retiredOnStop = true
    }

    /** Consumes and returns whether an active ephemeral file was retired on the prior `ON_STOP`. */
    fun consumeRetiredOnStop(): Boolean {
        if (!retiredOnStop) return false
        retiredOnStop = false
        return true
    }
}

/** Observes video tile transfer state and clears stale policy-block reasons once local, cancelled, or readmitted. */
@Suppress("LongParameterList")
@Composable
internal fun rememberVideoTileTransfer(
    binding: VideoTileBinding,
    state: VideoTileState,
    availability: VideoTileAvailability,
    cancelledByReader: Boolean,
    intentState: MutableState<AttachmentMaterializationIntent>,
    policyAllowsMaterialization: Boolean,
): TileTransfer {
    val startDownload = intentState.value.shouldMaterialize
    val hasLocal =
        availability.hasLocalFile || availability.cachedPlaintextOnEntry || availability.retainedPlaintextOnEntry
    videoPermissionRecoveryEffect(binding, state, intentState, policyAllowsMaterialization, hasLocal, cancelledByReader)
    val confirmedGalleryVideo = binding.gridTile && !binding.materializeAutomatically && binding.epoch != 0uL
    return rememberTileTransfer(
        controller = binding.controller,
        messageIdHex = binding.messageIdHex,
        attachmentIndex = binding.attachmentIndex,
        reference = binding.reference,
        mine = binding.mine && !confirmedGalleryVideo,
        suppressed = cancelledByReader,
        observeNative = startDownload || binding.batchDownloading,
        failedLocally = state.failed && !availability.hasLocalFile && !state.loading,
        storageBlockedLocally = state.storageFailed && state.failed && !availability.hasLocalFile && !state.loading,
        idleRemoteReady = availability.isIdleRemoteReady(startDownload),
        policyBlockReason = state.policyBlockReason,
        interactiveActive = intentState.value.readerRequested || binding.batchDownloading,
        showIdleFailure = !binding.materializeAutomatically,
        showIdleStorageBlock = confirmedGalleryVideo,
    )
}
