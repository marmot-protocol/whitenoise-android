@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackBackgroundFencedException
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.isEphemeralPlaybackFileName
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.media.requirePreview
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.attachmentTransferSlotKey
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

private class VoiceSlotWaiters {
    var active = 0
    var anyAdopted = false
}

private val voiceSlotWaitersLock = Any()
private val voiceSlotWaiters = HashMap<String, VoiceSlotWaiters>()

/**
 * Tracks concurrent owners waiting on a voice [slot] so an abandoned owner skips retiring a freshly published copy
 * when a replacement owner is already waiting on the same slot, while the last cancelled owner retires it only if no
 * sibling waiter adopted it.
 */
internal suspend fun <T> withVoiceSlotWaiter(
    slot: EphemeralPlaybackSlot,
    block: suspend (hasOtherWaiters: () -> Boolean) -> T,
): T {
    val state =
        synchronized(voiceSlotWaitersLock) {
            voiceSlotWaiters.getOrPut(slot.coordinationKey) { VoiceSlotWaiters() }.also { it.active++ }
        }
    var adopted = false
    return try {
        block { synchronized(voiceSlotWaitersLock) { state.active > 1 } }.also { adopted = true }
    } finally {
        val retireUnadopted =
            synchronized(voiceSlotWaitersLock) {
                if (adopted) state.anyAdopted = true
                state.active--
                if (state.active <= 0) {
                    if (voiceSlotWaiters[slot.coordinationKey] === state) {
                        voiceSlotWaiters.remove(slot.coordinationKey)
                    }
                    !state.anyAdopted
                } else {
                    false
                }
            }
        if (retireUnadopted) EphemeralPlaybackStore.retireIfUnadopted(slot)
    }
}

/** Retires a freshly published ephemeral playback file when all single-flight callers cancelled before adoption. */
internal fun retireAbandonedEphemeralMaterialization(result: EphemeralMaterializationResult) {
    if (result.newlyPublished) EphemeralPlaybackStore.retireIfUnadopted(result.file)
}

/**
 * Retires an ephemeral playback [file] when the owning composition disposes or replaces it. Active holds (such as
 * ongoing voice playback, transcription, or video export) keep the file alive until the last hold releases.
 */
@Suppress("FunctionNaming")
@Composable
internal fun RetireEphemeralPlaybackFileOnDispose(file: File?) {
    DisposableEffect(file) {
        onDispose {
            if (file != null) EphemeralPlaybackStore.retireIfTracked(file)
        }
    }
}

/**
 * Retires any ephemeral playback file held in [fileState] when replaced or when the owning composition disposes,
 * reading [fileState]'s latest value at disposal so a file assigned just before disposal cannot leak.
 */
@Suppress("FunctionNaming")
@Composable
internal fun RetireEphemeralPlaybackFileOnDispose(fileState: State<File?>) {
    val previous = remember(fileState) { arrayOfNulls<File>(1) }
    val current = fileState.value
    DisposableEffect(current) {
        val old = previous[0]
        if (old != null && old !== current) EphemeralPlaybackStore.retireIfTracked(old)
        previous[0] = current
        onDispose {}
    }
    DisposableEffect(fileState) {
        onDispose {
            val latest = fileState.value
            if (latest != null) EphemeralPlaybackStore.retireIfTracked(latest)
            val prev = previous[0]
            if (prev != null && prev !== latest) EphemeralPlaybackStore.retireIfTracked(prev)
            previous[0] = null
        }
    }
}

/**
 * Publishes one closeable playback source to a freshly allocated CSPRNG filename tracked in [EphemeralPlaybackStore].
 * Any failure, cancellation, background sweep, or concurrent message purge aborts the pending entry and schedules
 * off-main deletion. Throws [EphemeralPlaybackBackgroundFencedException] when rejected specifically by backgrounding.
 */
@Suppress("LongParameterList")
internal suspend fun publishEphemeralPlaybackSource(
    slot: EphemeralPlaybackSlot,
    attachmentKey: String,
    ciphertextSha256: String?,
    previewMediaType: String,
    expectedBackgroundGeneration: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
    allowWhileBackgrounded: Boolean = false,
    loadSource: suspend () -> AttachmentPlaintext,
): File {
    val entry =
        EphemeralPlaybackStore.beginPublication(
            slot = slot,
            expectedBackgroundGeneration = expectedBackgroundGeneration.takeUnless { allowWhileBackgrounded },
            allowWhileBackgrounded = allowWhileBackgrounded,
        )
    var committed = false
    return try {
        val permit =
            AttachmentCachePublication.capturePermit(
                attachmentKey = attachmentKey,
                ciphertextSha256 = ciphertextSha256,
            ) ?: throw staleOrBackgroundFencedException(
                slot,
                allowWhileBackgrounded,
                expectedBackgroundGeneration,
                "stale playback attachment publication",
            )
        withContext(Dispatchers.IO) {
            loadSource().use { source ->
                source.requirePreview(previewMediaType)
                val published =
                    AttachmentCachePublication.publishSourceWithPermit(
                        attachmentKey,
                        entry.file,
                        source,
                        permit,
                        slot.bodyToken,
                        slot.owner?.account,
                    ) &&
                        EphemeralPlaybackStore.commitPublication(entry)
                if (!published) {
                    throw staleOrBackgroundFencedException(
                        slot,
                        allowWhileBackgrounded,
                        expectedBackgroundGeneration,
                        "attachment cache publication aborted",
                    )
                }
                committed = true
                source.verification?.let { VerifiedDocument(entry.file, it) } ?: entry.file
            }
        }
    } finally {
        if (!committed) EphemeralPlaybackStore.abortPublication(entry)
    }
}

/** Tells a publication superseded by a background sweep or retired by a cleanup from one that failed. */
private fun staleOrBackgroundFencedException(
    slot: EphemeralPlaybackSlot,
    allowWhileBackgrounded: Boolean,
    expectedBackgroundGeneration: Long,
    fallbackMessage: String,
): IOException {
    val sweepGeneration = EphemeralPlaybackStore.currentBackgroundGeneration()
    return when {
        !allowWhileBackgrounded && sweepGeneration != expectedBackgroundGeneration ->
            EphemeralPlaybackBackgroundFencedException()
        slot.isBodyRetired() -> AttachmentBodyRetiredException(fallbackMessage)
        else -> IOException(fallbackMessage)
    }
}

/** Stable duration-cache key scoped to account, attachment slot/epoch, and ciphertext hash. */
internal fun voiceDurationCacheKey(
    controller: ConversationController,
    pillKey: String,
    reference: MediaAttachmentReferenceFfi,
): String = "${controller.boundAccountRef.orEmpty()}:$pillKey:${reference.ciphertextSha256}"

/** Only member-pinned received voice attachments may share a conversation's automatic A/V worker. */
internal fun receivedVoiceTrustDomain(
    controller: ConversationController,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    sender: String?,
): AutomaticAvDomain? = sender?.let { receivedVideoTrustDomain(controller, reference, mine, it) }

/**
 * True when a voice clip already has local plaintext bytes and a cached positive duration, so scroll-in can show Play
 * immediately and defer ephemeral file decryption until the user taps Play.
 */
internal fun canDeferCachedVoiceMaterialization(
    localFile: File?,
    hasLocalPlaintext: Boolean,
    totalDurationMs: Int,
    failed: Boolean,
): Boolean = localFile == null && hasLocalPlaintext && totalDurationMs > 0 && !failed

/**
 * True when a voice clip already has a cached positive duration while off-main local availability probes are still
 * pending, so automatic download policy waits for the availability result instead of decrypting eagerly on scroll-in.
 */
internal fun shouldWaitForCachedVoiceAvailability(
    hasLocal: Boolean,
    probesReady: Boolean,
    totalDurationMs: Int,
    failed: Boolean,
): Boolean = !hasLocal && !probesReady && totalDurationMs > 0 && !failed

/**
 * Guards concurrent Play taps while revalidating or lazily rematerializing a voice clip before invoking [onPlay] or
 * [onMissing].
 */
@Suppress("LongParameterList")
internal suspend fun startVoiceBubblePlayback(
    startingPlayback: MutableState<Boolean>,
    file: File?,
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
    validate: (File) -> File? = ::validatedAttachmentCacheFile,
    onMissing: () -> Unit,
    onPlay: suspend (File) -> Unit,
) {
    if (startingPlayback.value) return
    startingPlayback.value = true
    try {
        playOrRevalidateVoiceFile(
            file = file,
            request = request,
            runtime = runtime,
            retainedPlaintextOnEntry = retainedPlaintextOnEntry,
            validate = validate,
            onMissing = onMissing,
            onPlay = onPlay,
        )
    } finally {
        startingPlayback.value = false
    }
}

/**
 * Atomically acquires a live hold on [file] when it is an unretired ephemeral playback file (or a plain hold for
 * non-ephemeral test fixtures), re-materializing locally retained voice clips whenever [file] is null, retired, or
 * deleted (even if another hold such as transcription still keeps the retired path on disk). Invokes [onPlay] under
 * the live hold or [onMissing] when the attachment is no longer on the device.
 */
@Suppress("LongParameterList")
internal suspend fun playOrRevalidateVoiceFile(
    file: File?,
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
    validate: (File) -> File?,
    onMissing: () -> Unit,
    onPlay: suspend (File) -> Unit,
) {
    var held: File? = file?.let(::acquireLivePlaybackHold)
    try {
        val present =
            held?.let { live ->
                withContext(Dispatchers.IO) {
                    if (AttachmentPlaintextCache.isHeldFilePresent(live)) validate(live) else null
                }
            }
        val playable =
            if (present != null) {
                present
            } else {
                held?.let(::releaseCacheFileInUse)
                held = null
                val fresh = rematerializeLocalVoiceForPlay(request, runtime, retainedPlaintextOnEntry)
                fresh?.also { rematerialized ->
                    holdCacheFileInUse(rematerialized)
                    held = rematerialized
                }
            }
        if (playable == null) {
            onMissing()
            return
        }
        onPlay(playable)
    } finally {
        held?.let(::releaseCacheFileInUse)
    }
}

/**
 * Acquires a live hold on [file]: for ephemeral playback files, requires an unretired live entry in
 * [EphemeralPlaybackStore] so replay never reuses a retired file kept physically alive by transcription or deferred
 * deletion; for non-ephemeral files, takes an ordinary cache hold.
 */
internal fun acquireLivePlaybackHold(file: File): File? =
    if (isEphemeralPlaybackFileName(file.name)) {
        file.takeIf(EphemeralPlaybackStore::tryAcquireLiveHold)
    } else {
        file.also(::holdCacheFileInUse)
    }

/**
 * Re-materializes a voice clip from local retained or encrypted storage when its prior ephemeral playback copy was
 * retired (for example after playback stopped or the app backgrounded), without hitting relays.
 */
internal suspend fun rematerializeLocalVoiceForPlay(
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
): File? {
    val local =
        retainedPlaintextOnEntry ||
            request.controller.hasCachedAttachmentAfterHydration(request.messageIdHex, request.attachmentIndex)
    if (!local) return null
    return runCatchingCancellable { runtime.materialize(request) }.getOrNull()
}

/**
 * Runs lifecycle-gated automatic voice materialization in the foreground only, retiring any non-SingleFlight result
 * if cancellation lands before adoption.
 */
@Suppress("LongParameterList", "SuspendFunSwallowedCancellation") // afterProducerCancellation rethrows real cancels.
@Composable
internal fun voiceAutoMaterializationEffect(
    pillKey: String,
    epoch: ULong,
    localFileState: MutableState<File?>,
    intentState: MutableState<AttachmentMaterializationIntent>,
    reloadToken: Int,
    runtime: VoiceAttachmentPresentationRuntime,
    request: VoiceAttachmentMaterializationRequest,
    retainedPlaintextOnEntry: Boolean,
    deferLocalMaterialization: Boolean = false,
    onLoadingChanged: (Boolean) -> Unit,
    onSucceeded: () -> Unit,
    onFailed: (Throwable) -> Unit,
    onPolicyBlocked: (PolicyBlockReasonFfi?, AutomaticRefusalMarker) -> Unit = { _, _ -> },
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val backgroundRetry = rememberBackgroundFenceRetry(pillKey, epoch)
    val intent = intentState.value
    LaunchedEffect(
        request.controller,
        request.controller.appState.runtimeGeneration,
        pillKey,
        epoch,
        request.reference.ciphertextSha256,
        intent,
        reloadToken,
        runtime,
        lifecycleStarted,
        backgroundRetry.retryToken,
        deferLocalMaterialization,
    ) {
        if (!lifecycleStarted || localFileState.value != null || !intent.shouldMaterialize) return@LaunchedEffect
        if (deferLocalMaterialization) return@LaunchedEffect
        if (!request.mine && request.reference.sourceEpoch == 0uL) return@LaunchedEffect
        val appState = request.controller.appState
        val accountRef = request.controller.boundAccountRef ?: appState.activeAccountRef
        val startRevision = accountRef?.let(appState.attachmentPermissionRefresh.permissions::appliedRevision)
        val instant =
            retainedPlaintextOnEntry ||
                request.controller.hasCachedAttachment(request.messageIdHex, request.attachmentIndex)
        if (!instant) onLoadingChanged(true)
        try {
            val file = runtime.materialize(request.copy(priority = intent.priority))
            if (!currentCoroutineContext().isActive) {
                EphemeralPlaybackStore.retireIfUnadopted(file)
                currentCoroutineContext().ensureActive()
            }
            backgroundRetry.onSucceeded()
            localFileState.value = file
            onSucceeded()
        } catch (cancelled: CancellationException) {
            intentState.value = intentState.value.afterProducerCancellation(cancelled)
        } catch (_: EphemeralPlaybackBackgroundFencedException) {
            backgroundRetry.onBackgroundFenced()
        } catch (
            @Suppress("TooGenericExceptionCaught") cause: Throwable,
        ) {
            intentState.value =
                intent.afterMaterializationFailure(
                    cause = cause,
                    onPolicyBlocked = { reason ->
                        val slotKey = attachmentTransferSlotKey(request.messageIdHex, request.attachmentIndex)
                        request.controller.attachmentTransfers.supersedeNativeOutcomeRead(slotKey)
                        onPolicyBlocked(reason, cause.automaticRefusalMarker(startRevision))
                    },
                    currentIntent = intentState.value,
                    onFailure = onFailed,
                )
        } finally {
            onLoadingChanged(false)
        }
    }
}

/**
 * Renders received-voice transcription wired to revalidate and rematerialize locally available audio when normal
 * playback completion retired its prior ephemeral file. A copy prepared for Play or retired after it is only the
 * transcription's next input, so [localFile] changing never restarts a running recognition.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ReceivedVoiceBubbleTranscription(
    localFile: File?,
    pillKey: String,
    audioTranscription: AudioTranscriptionToggleState,
    completedTranscriptInFooter: Boolean,
    locallyAvailable: Boolean,
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
) {
    ReceivedAudioTranscription(
        file = localFile,
        attachmentKey = pillKey,
        toggle = audioTranscription,
        completedInFooter = completedTranscriptInFooter,
        fallbackScope = rememberVoiceTranscription(request.controller.appState, request.controller),
        locallyAvailable = locallyAvailable,
        rematerializeForTranscription = {
            rematerializeLocalVoiceForTranscription(request, runtime, retainedPlaintextOnEntry)
        },
    )
}

/**
 * Returns a live voice file for transcription or rematerializes locally available audio, tagging [newlyPublished] so
 * transcription only retires copies it created rather than live files shared with another surface.
 */
internal suspend fun rematerializeLocalVoiceForTranscription(
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
): EphemeralMaterializationResult? {
    val existing =
        withContext(Dispatchers.IO) {
            cachedVoiceAttachmentFile(
                request.context,
                request.messageIdHex,
                request.attachmentIndex,
                request.reference,
                request.controller.boundAccountRef.orEmpty(),
                request.controller.group.groupIdHex,
            )
        }
    return if (existing != null) {
        EphemeralMaterializationResult(existing, newlyPublished = false)
    } else {
        rematerializeLocalVoiceForPlay(request, runtime, retainedPlaintextOnEntry)?.let { fresh ->
            EphemeralMaterializationResult(
                file = fresh,
                newlyPublished = !EphemeralPlaybackStore.hasBeenLookedUp(fresh),
            )
        }
    }
}

/** Computes the clamped 0..1 playback progress fraction for a voice clip. */
internal fun voiceProgressFraction(
    activePositionMs: Int,
    activeDurationMs: Int,
): Float = if (activeDurationMs > 0) (activePositionMs.toFloat() / activeDurationMs.toFloat()).coerceIn(0f, 1f) else 0f

/** Returns a seek handler while [active] and [activeDurationMs] is positive, otherwise null. */
internal fun voiceSeekHandler(
    active: Boolean,
    activeDurationMs: Int,
    pillKey: String,
    runtime: VoiceAttachmentPresentationRuntime,
): ((Float) -> Unit)? =
    if (active && activeDurationMs > 0) {
        { fraction -> runtime.seekTo(pillKey, (fraction * activeDurationMs).toInt()) }
    } else {
        null
    }

/** Observes playback failures for [pillKey] and invokes [onInvalidateCache] when the local file is corrupt. */
@Composable
internal fun voicePlaybackFailureEffect(
    pillKey: String,
    epoch: ULong,
    mediaType: String,
    runtime: VoiceAttachmentPresentationRuntime,
    onInvalidateCache: suspend () -> Unit,
) {
    LaunchedEffect(pillKey, epoch, mediaType, runtime) {
        runtime.playbackFailures.collect { failure ->
            if (failure.key == pillKey && failure.invalidatesCache) onInvalidateCache()
        }
    }
}

/** Dispatches a voice bubble action button tap across retry, download, pause, and play states. */
@Suppress("LongParameterList")
internal fun handleVoiceBubbleActionClick(
    failed: Boolean,
    loading: Boolean,
    voiceReadyForPlay: Boolean,
    isPlayingThis: Boolean,
    onRetry: () -> Unit,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onPlay: () -> Unit,
) {
    when {
        failed -> onRetry()
        loading || !voiceReadyForPlay -> onDownload()
        isPlayingThis -> onPause()
        else -> onPlay()
    }
}

/** True when either a live playback copy or locally retained audio is available for transcription. */
internal fun hasTranscriptAudioSource(
    file: File?,
    locallyAvailable: Boolean,
): Boolean = file != null || locallyAvailable

/** Verifies off-main that a held playback [file] is still present on disk and non-empty. */
private suspend fun validateHeldPlaybackFile(file: File): Boolean =
    withContext(Dispatchers.IO) {
        AttachmentPlaintextCache.isHeldFilePresent(file) && validatedAttachmentCacheFile(file) != null
    }

/**
 * Acquires a transcription-specific audio lease inside one `try/finally` so cancellation during IO validation can
 * never leak a hold: reuses [file] only when live and present on disk, otherwise rematerializes locally available
 * audio via [rematerialize] and retires only transcription-created copies in `finally` on completion, failure, or
 * cancellation.
 */
internal suspend fun <T> withTranscriptionAudioLease(
    file: File?,
    rematerialize: (suspend () -> EphemeralMaterializationResult?)?,
    block: suspend (File?) -> T,
): T {
    var held: File? = null
    var ownedByTranscription = false
    return try {
        val existingCandidate = file?.let(::acquireLivePlaybackHold)
        if (existingCandidate != null) {
            held = existingCandidate
            if (!validateHeldPlaybackFile(existingCandidate)) {
                held = null
                releaseCacheFileInUse(existingCandidate)
            }
        }
        val rematerialized = if (held == null && rematerialize != null) rematerialize() else null
        val candidate = rematerialized?.let { acquireLivePlaybackHold(it.file) }
        if (rematerialized != null && candidate != null) {
            ownedByTranscription = rematerialized.newlyPublished
            held = candidate
            if (!validateHeldPlaybackFile(candidate)) {
                held = null
                if (ownedByTranscription) EphemeralPlaybackStore.retireIfTracked(candidate)
                ownedByTranscription = false
                releaseCacheFileInUse(candidate)
            }
        }
        block(held)
    } finally {
        held?.let { leased ->
            if (ownedByTranscription) EphemeralPlaybackStore.retireIfTracked(leased)
            releaseCacheFileInUse(leased)
        }
    }
}
