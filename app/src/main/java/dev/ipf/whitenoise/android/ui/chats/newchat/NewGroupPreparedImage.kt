package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PreparedGroupImageUploadFfi
import dev.ipf.marmotkit.PreparedGroupImageUploadStateFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.MarmotTraceSection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Background staging and Blossom upload state for the currently chosen founding group picture. */
internal sealed interface PreparedGroupImageState {
    data object Idle : PreparedGroupImageState

    data class Staging(
        val image: ImageUploadDraft,
    ) : PreparedGroupImageState

    data class Uploading(
        val image: ImageUploadDraft,
        val uploadId: String,
    ) : PreparedGroupImageState

    data class Uploaded(
        val image: ImageUploadDraft,
        val uploadId: String,
    ) : PreparedGroupImageState

    data class Failed(
        val image: ImageUploadDraft,
        val uploadId: String?,
    ) : PreparedGroupImageState
}

/** Coordinates prepared-image sync on setup entry/updates without bloating the host composable. */
@Composable
internal fun syncNewGroupPreparedImage(
    preparedImage: NewGroupPreparedImageController,
    image: ImageUploadDraft?,
    eligible: Boolean,
) {
    DisposableEffect(preparedImage, image, eligible) {
        preparedImage.sync(image = image, shouldStartNewUpload = eligible)
        if (eligible) preparedImage.retryUpload()
        onDispose {}
    }
}

/** Narrow native boundary for prepared founding-image staging, upload, and status queries. */
internal interface PreparedGroupImageBackend {
    /** Validates, strips metadata, encrypts, and durably stages [plaintext] without network I/O. */
    suspend fun stage(
        accountRef: String,
        plaintext: ByteArray,
        mediaType: String,
    ): PreparedGroupImageUploadFfi

    /** Uploads a previously staged [uploadId] to Blossom without re-staging. */
    suspend fun upload(
        accountRef: String,
        uploadId: String,
    ): PreparedGroupImageUploadFfi

    /** Reads the durable status of [uploadId] without network I/O. */
    suspend fun status(
        accountRef: String,
        uploadId: String,
    ): PreparedGroupImageUploadFfi
}

/** Production backend routing local SQLCipher reads/writes to `marmotIo` and Blossom upload to `marmotTransfer`. */
internal fun appStatePreparedGroupImageBackend(
    appState: WhiteNoiseAppState,
    isCurrent: () -> Boolean,
): PreparedGroupImageBackend =
    object : PreparedGroupImageBackend {
        /** Stages encrypted image bytes on `marmotIo` if the owning flow is still current. */
        override suspend fun stage(
            accountRef: String,
            plaintext: ByteArray,
            mediaType: String,
        ): PreparedGroupImageUploadFfi =
            appState.marmotIo {
                if (!isCurrent()) throw CancellationException("Group image staging owner replaced")
                stagePreparedGroupImage(accountRef, plaintext, mediaType)
            }

        /** Uploads the staged ciphertext on `marmotTransfer` if the owning flow is still current. */
        override suspend fun upload(
            accountRef: String,
            uploadId: String,
        ): PreparedGroupImageUploadFfi =
            appState.marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD) {
                if (!isCurrent()) throw CancellationException("Group image upload owner replaced")
                uploadPreparedGroupImage(accountRef, uploadId)
            }

        /** Queries MDK's prepared upload status on `marmotIo` if the owning flow is still current. */
        override suspend fun status(
            accountRef: String,
            uploadId: String,
        ): PreparedGroupImageUploadFfi =
            appState.marmotIo {
                if (!isCurrent()) throw CancellationException("Group image status owner replaced")
                preparedGroupImageStatus(accountRef, uploadId)
            }
    }

/** Remembers a lifecycle-owned prepared-image controller scoped to the current account and runtime. */
@Composable
internal fun rememberNewGroupPreparedImageController(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    isCurrent: () -> Boolean,
): NewGroupPreparedImageController {
    val controllerScope =
        remember(appState, accountRef) {
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
    val controller =
        remember(appState, accountRef, controllerScope) {
            NewGroupPreparedImageController(
                scope = controllerScope,
                accountRef = accountRef.orEmpty(),
                isCurrent = { accountRef != null && isCurrent() },
                backend = appStatePreparedGroupImageBackend(appState, isCurrent),
            )
        }
    DisposableEffect(controller, controllerScope) {
        onDispose {
            controller.dispose()
            controllerScope.cancel()
        }
    }
    return controller
}

/**
 * The status of [uploadId], or null when it can't be read. Leaving the screen ends the read but not the creation,
 * which then sends the photo with the group itself.
 */
@Suppress("SuspendFunSwallowedCancellation") // Rethrows real cancellation; absorbs only the closed screen's.
private suspend fun PreparedGroupImageBackend.statusForCreate(
    accountRef: String,
    uploadId: String,
): PreparedGroupImageUploadFfi? =
    try {
        runCatchingCancellable { status(accountRef, uploadId) }.getOrNull()
    } catch (_: CancellationException) {
        // Only the read lost its screen; a cancelled creation still stops here.
        currentCoroutineContext().ensureActive()
        null
    }

/**
 * Coordinates speculative background staging and Blossom upload of a chosen founding group picture.
 *
 * All public methods run on the Main-confined UI/mutation dispatcher; native work hops onto
 * `marmotIo` / `marmotTransfer` inside [PreparedGroupImageBackend].
 */
internal class NewGroupPreparedImageController(
    private val scope: CoroutineScope,
    private val accountRef: String,
    private val isCurrent: () -> Boolean,
    private val backend: PreparedGroupImageBackend,
) {
    var state: PreparedGroupImageState = PreparedGroupImageState.Idle
        private set

    private var activeJob: Job? = null
    private var generation = 0

    /**
     * Reconciles background pre-upload work with the currently selected [image].
     *
     * Replacing or clearing [image] cancels stale work immediately. An already-started upload is
     * allowed to finish even if [shouldStartNewUpload] flips to `false` (for example, toggling
     * disappearing messages); eligibility is enforced again at Create time.
     */
    fun sync(
        image: ImageUploadDraft?,
        shouldStartNewUpload: Boolean = true,
    ) {
        if (!isCurrent() || accountRef.isEmpty()) {
            cancelActiveJob()
            state = PreparedGroupImageState.Idle
            return
        }
        if (image == null) {
            cancelActiveJob()
            state = PreparedGroupImageState.Idle
            return
        }
        val currentImage = state.imageOrNull()
        if (currentImage != null && !sameImage(currentImage, image)) {
            cancelActiveJob()
            state = PreparedGroupImageState.Idle
        }
        when (state) {
            is PreparedGroupImageState.Staging,
            is PreparedGroupImageState.Uploading,
            is PreparedGroupImageState.Uploaded,
            is PreparedGroupImageState.Failed,
            -> return
            PreparedGroupImageState.Idle -> {
                if (shouldStartNewUpload) {
                    launchPrepareAndUpload(image, existingUploadId = null)
                }
            }
        }
    }

    /** Retries a failed background upload, reusing its durable `uploadId` when staging already succeeded. */
    fun retryUpload() {
        if (!isCurrent() || accountRef.isEmpty()) return
        val failed = state as? PreparedGroupImageState.Failed ?: return
        launchPrepareAndUpload(failed.image, existingUploadId = failed.uploadId)
    }

    /**
     * Returns an already-uploaded `uploadId` for [image] ready for `createGroupWithPreparedInitialImage`,
     * or `null` when Create must fall back to `createGroupWithOptionsDetailed`.
     *
     * When a staged `uploadId` is in [PreparedGroupImageState.Failed], performs one fast R1 status
     * check in case a detached native upload finished in MDK's media worker.
     */
    suspend fun resolveUploadedIdForCreate(image: ImageUploadDraft?): String? {
        if (!isCurrent() || accountRef.isEmpty() || image == null) return null
        return when (val current = state) {
            is PreparedGroupImageState.Uploaded -> current.uploadId.takeIf { sameImage(current.image, image) }
            is PreparedGroupImageState.Failed -> {
                val uploadId = current.uploadId
                val expectedGeneration = generation
                val status =
                    if (uploadId != null && sameImage(current.image, image)) {
                        backend.statusForCreate(accountRef, uploadId)
                    } else {
                        null
                    }
                val ready = status?.state?.isReadyForCreate() == true
                if (ready && isOwned(expectedGeneration) && state === current) {
                    state = PreparedGroupImageState.Uploaded(current.image, checkNotNull(uploadId))
                    uploadId
                } else {
                    null
                }
            }
            PreparedGroupImageState.Idle,
            is PreparedGroupImageState.Staging,
            is PreparedGroupImageState.Uploading,
            -> null
        }
    }

    /**
     * Cancels in-flight background work before inline fallback starts so two Blossom uploads do not race.
     * Leaves [PreparedGroupImageState.Uploaded] intact and preserves any already-staged `uploadId`.
     */
    fun cancelInFlightForInlineFallback() {
        when (val current = state) {
            is PreparedGroupImageState.Staging -> {
                cancelActiveJob()
                state = PreparedGroupImageState.Failed(current.image, uploadId = null)
            }
            is PreparedGroupImageState.Uploading -> {
                cancelActiveJob()
                state = PreparedGroupImageState.Failed(current.image, uploadId = current.uploadId)
            }
            PreparedGroupImageState.Idle,
            is PreparedGroupImageState.Uploaded,
            is PreparedGroupImageState.Failed,
            -> Unit
        }
    }

    /**
     * Reconciles a rejected [PreparedGroupImageState.Uploaded] entry against MDK status.
     *
     * Returns `true` only when MDK confirms the upload is missing (`InvalidMediaReference`) or not
     * ready (`STAGED`, `FAILED`, `UPLOADING`), clearing or downgrading local state so Create can
     * fall back inline safely. Returns `false` and retains the ID on `CONSUMED`, `UPLOADED`, or
     * transient errors so idempotent retry is never compromised.
     */
    suspend fun invalidateUnusableUpload(uploadId: String): Boolean {
        val current = (state as? PreparedGroupImageState.Uploaded)?.takeIf { it.uploadId == uploadId }
        if (current == null || !isCurrent() || accountRef.isEmpty()) return false
        val expectedGeneration = generation
        val statusResult = runCatchingCancellable { backend.status(accountRef, uploadId) }
        val failure = statusResult.exceptionOrNull()
        val status = statusResult.getOrNull()
        return when {
            failure is MarmotKitException.InvalidMediaReference -> {
                if (isOwned(expectedGeneration) && state === current) {
                    state = PreparedGroupImageState.Failed(current.image, uploadId = null)
                }
                true
            }
            status != null && !status.state.isReadyForCreate() -> {
                if (isOwned(expectedGeneration) && state === current) {
                    state = PreparedGroupImageState.Failed(current.image, uploadId = uploadId)
                }
                true
            }
            else -> false
        }
    }

    /** Cancels active background work and fences late continuations when the owning flow exits. */
    fun dispose() {
        cancelActiveJob()
        state =
            when (val current = state) {
                is PreparedGroupImageState.Staging -> PreparedGroupImageState.Idle
                is PreparedGroupImageState.Uploading ->
                    PreparedGroupImageState.Failed(current.image, uploadId = current.uploadId)
                PreparedGroupImageState.Idle,
                is PreparedGroupImageState.Uploaded,
                is PreparedGroupImageState.Failed,
                -> current
            }
    }

    /** Cancels any previous upload job and launches a fresh or resumed staging/upload attempt. */
    @Suppress("TooGenericExceptionCaught") // Background pre-upload must silently fall back on any failure.
    private fun launchPrepareAndUpload(
        image: ImageUploadDraft,
        existingUploadId: String?,
    ) {
        cancelActiveJob()
        val runGeneration = ++generation
        activeJob =
            scope.launch {
                var activeUploadId = existingUploadId
                try {
                    val result =
                        if (existingUploadId != null) {
                            resumeExistingUpload(runGeneration, image, existingUploadId) { activeUploadId = it }
                        } else {
                            stageAndUploadFresh(runGeneration, image) { activeUploadId = it }
                        }
                    if (result != null && isOwned(runGeneration)) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        state =
                            if (result.state.isReadyForCreate()) {
                                PreparedGroupImageState.Uploaded(image, result.uploadId)
                            } else {
                                PreparedGroupImageState.Failed(image, result.uploadId)
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (isOwned(runGeneration)) {
                        state = PreparedGroupImageState.Failed(image, uploadId = activeUploadId)
                    }
                }
            }
    }

    /** Checks MDK status for [uploadId] before retrying Blossom upload or re-staging evicted records. */
    private suspend fun resumeExistingUpload(
        runGeneration: Int,
        image: ImageUploadDraft,
        uploadId: String,
        onUploadIdChanged: (String?) -> Unit,
    ): PreparedGroupImageUploadFfi? {
        kotlin.coroutines.coroutineContext.ensureActive()
        if (!isOwned(runGeneration)) return null
        state = PreparedGroupImageState.Uploading(image, uploadId)
        val statusResult = runCatchingCancellable { backend.status(accountRef, uploadId) }
        val failure = statusResult.exceptionOrNull()
        return if (failure is MarmotKitException.InvalidMediaReference) {
            onUploadIdChanged(null)
            stageAndUploadFresh(runGeneration, image, onUploadIdChanged)
        } else {
            val status = statusResult.getOrThrow()
            kotlin.coroutines.coroutineContext.ensureActive()
            if (!isOwned(runGeneration)) {
                null
            } else {
                when (status.state) {
                    PreparedGroupImageUploadStateFfi.UPLOADED,
                    PreparedGroupImageUploadStateFfi.CONSUMED,
                    -> status
                    PreparedGroupImageUploadStateFfi.UPLOADING -> {
                        // Native worker already owns this upload; avoid colliding with MDK's reservation.
                        state = PreparedGroupImageState.Failed(image, uploadId)
                        null
                    }
                    PreparedGroupImageUploadStateFfi.STAGED,
                    PreparedGroupImageUploadStateFfi.FAILED,
                    -> backend.upload(accountRef, uploadId)
                }
            }
        }
    }

    /** Stages a new founding image locally and uploads its encrypted blob to Blossom. */
    private suspend fun stageAndUploadFresh(
        runGeneration: Int,
        image: ImageUploadDraft,
        onStaged: (String) -> Unit,
    ): PreparedGroupImageUploadFfi? {
        kotlin.coroutines.coroutineContext.ensureActive()
        if (!isOwned(runGeneration)) return null
        state = PreparedGroupImageState.Staging(image)
        val staged = backend.stage(accountRef, image.plaintext, image.mediaType)
        kotlin.coroutines.coroutineContext.ensureActive()
        return if (!isOwned(runGeneration)) {
            null
        } else {
            onStaged(staged.uploadId)
            if (staged.state == PreparedGroupImageUploadStateFfi.UPLOADED) {
                staged
            } else {
                state = PreparedGroupImageState.Uploading(image, staged.uploadId)
                backend.upload(accountRef, staged.uploadId)
            }
        }
    }

    /** True while the owning flow is still active and [expectedGeneration] has not been superseded. */
    private fun isOwned(expectedGeneration: Int): Boolean = isCurrent() && generation == expectedGeneration

    /** Advances the generation token and cancels any active background staging/upload job. */
    private fun cancelActiveJob() {
        generation++
        activeJob?.cancel()
        activeJob = null
    }
}

/** True when MDK reports an upload state usable for `createGroupWithPreparedInitialImage`. */
private fun PreparedGroupImageUploadStateFfi.isReadyForCreate(): Boolean =
    this == PreparedGroupImageUploadStateFfi.UPLOADED || this == PreparedGroupImageUploadStateFfi.CONSUMED

/** Returns the image currently tracked by this state, or `null` when idle. */
private fun PreparedGroupImageState.imageOrNull(): ImageUploadDraft? =
    when (this) {
        PreparedGroupImageState.Idle -> null
        is PreparedGroupImageState.Staging -> image
        is PreparedGroupImageState.Uploading -> image
        is PreparedGroupImageState.Uploaded -> image
        is PreparedGroupImageState.Failed -> image
    }

/** Compares two drafts using reference identity first, falling back to content equality. */
private fun sameImage(
    first: ImageUploadDraft,
    second: ImageUploadDraft,
): Boolean = first === second || first == second
