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
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private val voiceSlotWaiters = ConcurrentHashMap<String, AtomicInteger>()

/**
 * Tracks concurrent owners waiting on a voice [slot] so an abandoned owner skips retiring a freshly published copy
 * when a replacement owner is already waiting on the same slot, while the last cancelled owner still retires it.
 */
internal suspend fun <T> withVoiceSlotWaiter(
    slot: EphemeralPlaybackSlot,
    block: suspend (hasOtherWaiters: () -> Boolean) -> T,
): T {
    val counter = voiceSlotWaiters.computeIfAbsent(slot.coordinationKey) { AtomicInteger(0) }
    counter.incrementAndGet()
    var adopted = false
    return try {
        block { counter.get() > 1 }.also { adopted = true }
    } finally {
        if (counter.decrementAndGet() <= 0) {
            voiceSlotWaiters.remove(slot.coordinationKey, counter)
            if (!adopted) EphemeralPlaybackStore.retireIfUnadopted(slot)
        }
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
    expectedStoreBackgroundGeneration: Long = EphemeralPlaybackStore.currentBackgroundGeneration(),
    expectedPublicationBackgroundGeneration: Long = AttachmentCachePublication.currentPlaybackBackgroundGeneration(),
    allowWhileBackgrounded: Boolean = false,
    loadSource: suspend () -> AttachmentPlaintext,
): File {
    val entry =
        EphemeralPlaybackStore.beginPublication(
            slot = slot,
            expectedBackgroundGeneration = expectedStoreBackgroundGeneration.takeUnless { allowWhileBackgrounded },
            allowWhileBackgrounded = allowWhileBackgrounded,
        )
    var committed = false
    return try {
        val permit =
            AttachmentCachePublication.capturePermit(
                attachmentKey = attachmentKey,
                ciphertextSha256 = ciphertextSha256,
                fenceOnPlaybackBackground = !allowWhileBackgrounded,
                expectedPlaybackBackgroundGeneration =
                    expectedPublicationBackgroundGeneration.takeUnless { allowWhileBackgrounded },
            ) ?: throw staleOrBackgroundFencedException(
                allowWhileBackgrounded,
                expectedStoreBackgroundGeneration,
                expectedPublicationBackgroundGeneration,
                "stale playback attachment publication",
            )
        withContext(Dispatchers.IO) {
            loadSource().use { source ->
                source.requirePreview(previewMediaType)
                val published =
                    AttachmentCachePublication.publishSourceWithPermit(attachmentKey, entry.file, source, permit) &&
                        EphemeralPlaybackStore.commitPublication(entry)
                if (!published) {
                    throw staleOrBackgroundFencedException(
                        allowWhileBackgrounded,
                        expectedStoreBackgroundGeneration,
                        expectedPublicationBackgroundGeneration,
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

/** Returns a background-fenced exception when a background sweep superseded this publication. */
private fun staleOrBackgroundFencedException(
    allowWhileBackgrounded: Boolean,
    expectedStoreBgGen: Long,
    expectedPubBgGen: Long,
    fallbackMessage: String,
): IOException {
    val fenced =
        !allowWhileBackgrounded &&
            (
                !AttachmentCachePublication.isPlaybackBackgroundCurrent(expectedPubBgGen) ||
                    EphemeralPlaybackStore.currentBackgroundGeneration() != expectedStoreBgGen
            )
    return if (fenced) EphemeralPlaybackBackgroundFencedException() else IOException(fallbackMessage)
}

/**
 * Atomically acquires a live hold on [file] when it is an unretired ephemeral playback file (or a plain hold for
 * non-ephemeral test fixtures), re-materializing locally retained voice clips whenever [file] was retired or deleted
 * (even if another hold such as transcription still keeps the retired path on disk). Invokes [onPlay] under the live
 * hold or [onMissing] when the attachment is no longer on the device.
 */
@Suppress("LongParameterList")
internal suspend fun playOrRevalidateVoiceFile(
    file: File,
    request: VoiceAttachmentMaterializationRequest,
    runtime: VoiceAttachmentPresentationRuntime,
    retainedPlaintextOnEntry: Boolean,
    validate: () -> File?,
    onMissing: () -> Unit,
    onPlay: suspend (File) -> Unit,
) {
    var held: File? = acquireLivePlaybackHold(file)
    try {
        val present =
            held?.let { live ->
                withContext(Dispatchers.IO) {
                    if (AttachmentPlaintextCache.isHeldFilePresent(live)) validate() else null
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
    onLoadingChanged: (Boolean) -> Unit,
    onSucceeded: () -> Unit,
    onFailed: (Throwable) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleStarted = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val backgroundRetry = rememberBackgroundFenceRetry(pillKey, epoch)
    val intent = intentState.value
    LaunchedEffect(pillKey, epoch, intent, reloadToken, runtime, lifecycleStarted, backgroundRetry.retryToken) {
        if (!lifecycleStarted || localFileState.value != null || !intent.shouldMaterialize) return@LaunchedEffect
        if (!request.mine && request.reference.sourceEpoch == 0uL) return@LaunchedEffect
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
            intentState.value = intentState.value.afterMaterializationFailure(cause, onFailed)
        }
        onLoadingChanged(false)
    }
}

/**
 * Renders received-voice transcription wired to revalidate and rematerialize locally available audio when normal
 * playback completion retired its prior ephemeral file.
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
    androidx.compose.runtime.key(localFile) {
        ReceivedAudioTranscription(
            file = localFile,
            attachmentKey = pillKey,
            toggle = audioTranscription,
            completedInFooter = completedTranscriptInFooter,
            locallyAvailable = locallyAvailable,
            rematerializeForTranscription = {
                rematerializeLocalVoiceForPlay(request, runtime, retainedPlaintextOnEntry)
            },
        )
    }
}

/** True when either a live playback copy or locally retained audio is available for transcription. */
internal fun hasTranscriptAudioSource(
    file: File?,
    locallyAvailable: Boolean,
): Boolean = file != null || locallyAvailable

/**
 * Acquires a transcription-specific audio lease inside one `try/finally` so cancellation during IO validation can
 * never leak a hold: reuses [file] only when live and present on disk, otherwise rematerializes locally available
 * audio via [rematerialize] and retires the transcription-created copy in `finally` on completion, failure, or cancel.
 */
internal suspend fun <T> withTranscriptionAudioLease(
    file: File?,
    rematerialize: (suspend () -> File?)?,
    block: suspend (File?) -> T,
): T {
    var held: File? = null
    var ownedByTranscription = false
    return try {
        if (file != null) {
            val candidate = acquireLivePlaybackHold(file)
            if (candidate != null) {
                held = candidate
                val valid =
                    withContext(Dispatchers.IO) {
                        AttachmentPlaintextCache.isHeldFilePresent(candidate) &&
                            validatedAttachmentCacheFile(candidate) != null
                    }
                if (!valid) {
                    held = null
                    releaseCacheFileInUse(candidate)
                }
            }
        }
        if (held == null && rematerialize != null) {
            val rematerialized = rematerialize()
            if (rematerialized != null) {
                val candidate = acquireLivePlaybackHold(rematerialized) ?: rematerialized.also(::holdCacheFileInUse)
                ownedByTranscription = true
                held = candidate
                val valid =
                    withContext(Dispatchers.IO) {
                        AttachmentPlaintextCache.isHeldFilePresent(candidate) &&
                            validatedAttachmentCacheFile(candidate) != null
                    }
                if (!valid) {
                    held = null
                    ownedByTranscription = false
                    EphemeralPlaybackStore.retireIfTracked(candidate)
                    releaseCacheFileInUse(candidate)
                }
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
