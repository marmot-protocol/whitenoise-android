package dev.ipf.whitenoise.android.updates

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

// Interface actions, injectable seams, and cancellation helpers share one operation owner.
@Suppress("LongParameterList", "TooManyFunctions")
internal class ZapstoreAppSelfUpdateFlow(
    private val appContext: Context,
    private val client: ZapstoreReleaseClient = ZapstoreReleaseClient(),
    private val downloader: AppSelfUpdateDownloader = AppSelfUpdateDownloader(),
    private val primaryAbiProvider: () -> String =
        {
            android.os.Build.SUPPORTED_ABIS
                .firstOrNull()
                .orEmpty()
        },
    private val resolveAsset: suspend (version: String, platformId: String) -> ZapstoreApkAsset? =
        { version, platformId ->
            ZapstoreApkAssetResolver.resolveApkAsset(client, version, platformId)
        },
    private val verifyPackage: suspend (apkFile: File, expectedVersion: String) -> Boolean = { file, version ->
        withContext(Dispatchers.IO) { AppSelfUpdateInstaller.isTrustedUpdatePackage(appContext, file, version) }
    },
    private val installPackage: suspend (
        context: Context,
        apkFile: File,
        shouldCommit: () -> Boolean,
        claimCommit: () -> Boolean,
    ) -> Boolean = { context, file, shouldCommit, claimCommit ->
        withContext(Dispatchers.IO) {
            AppSelfUpdateInstaller.launchInstall(
                context = context,
                apkFile = file,
                hooks =
                    AppSelfUpdateInstaller.InstallSessionHooks(
                        shouldCommit = shouldCommit,
                        claimCommit = claimCommit,
                    ),
            )
        }
    },
) : AppSelfUpdateFlow {
    override var state: AppSelfUpdateState = AppSelfUpdateState.Idle
        private set

    private var activeJob: Job? = null
    private val operationMutex = Mutex()
    private val commitArbitrationLock = Any()
    private var verifiedApkFile: File? = null

    /** The asset the person last confirmed, whose kept part a retry may continue without asking again. */
    private var confirmedAsset: ZapstoreApkAsset? = null

    @Volatile
    private var operationGeneration = 0L
    private var committedGeneration: Long? = null

    /** Resolve a publisher-verified asset only after the preceding operation has finished cleanup. */
    override fun start(
        scope: CoroutineScope,
        version: String,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) = resolve(scope, version, reuseConfirmation = null, onStateChanged)

    /**
     * Resolves the asset for [version]. When it equals [reuseConfirmation], the signed file is unchanged since
     * the person confirmed it, so the download continues at once. Any other asset asks for confirmation again.
     */
    private fun resolve(
        scope: CoroutineScope,
        version: String,
        reuseConfirmation: ZapstoreApkAsset?,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        if (isCommitClaimed()) return
        cancelOperation(deleteVerifiedApk = true, onStateChanged = null)
        val generation = operationGeneration
        launchOperation(scope, generation, AppSelfUpdateState.Resolving, onStateChanged) {
            runCatching {
                val primaryAbi = primaryAbiProvider()
                if (!AndroidAbi.isSupportedPrimaryAbi(primaryAbi)) {
                    fail(R.string.app_self_update_no_asset, retryable = true, onStateChanged)
                    return@launchOperation
                }
                val platformId = AndroidAbi.platformIdForPrimaryAbi(primaryAbi)
                val asset = resolveAsset(version, platformId)
                ensureCurrentOperation(generation)
                if (asset == null) {
                    fail(R.string.app_self_update_no_asset, retryable = true, onStateChanged)
                    return@launchOperation
                }
                if (asset == reuseConfirmation) {
                    withContext(Dispatchers.Main.immediate) {
                        ensureCurrentOperation(generation)
                        beginDownload(scope, asset, onStateChanged)
                    }
                } else {
                    transition(AppSelfUpdateState.Confirming(asset), onStateChanged)
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                ensureCurrentOperation(generation)
                fail(R.string.app_self_update_resolve_failed, retryable = true, onStateChanged)
            }
        }
    }

    /** Keeps checksum and package trust inside one owned operation; ready states require both checks. */
    override fun confirmDownload(
        scope: CoroutineScope,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        val asset = (state as? AppSelfUpdateState.Confirming)?.asset ?: return
        beginDownload(scope, asset, onStateChanged)
    }

    /** Downloads the confirmed [asset], continuing its kept part when one matches. */
    private fun beginDownload(
        scope: CoroutineScope,
        asset: ZapstoreApkAsset,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        cancelOperation(deleteVerifiedApk = true, onStateChanged = null)
        confirmedAsset = asset
        val generation = operationGeneration
        val destination = AppSelfUpdateStorage.apkFileForVersion(appContext, asset.version)
        launchOperation(
            scope,
            generation,
            AppSelfUpdateState.Downloading(asset, 0L, asset.sizeBytes),
            onStateChanged,
        ) {
            try {
                downloadAndVerify(asset, destination, generation, onStateChanged)
            } finally {
                if (verifiedApkFile != destination) AppSelfUpdateStorage.deleteFile(destination)
            }
        }
    }

    /**
     * Register ownership before callbacks can cancel or replace it. The mutex holds through cleanup,
     * so canceling any number of waiting replacements cannot bypass a noncooperative verifier.
     */
    @Suppress("TooGenericExceptionCaught") // Cancel registered work before propagating any callback failure.
    private fun launchOperation(
        scope: CoroutineScope,
        generation: Long,
        initialState: AppSelfUpdateState,
        onStateChanged: (AppSelfUpdateState) -> Unit,
        operation: suspend () -> Unit,
    ) {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                operationMutex.withLock {
                    ensureCurrentOperation(generation)
                    operation()
                }
            }
        activeJob = job
        try {
            transition(initialState, onStateChanged)
        } catch (error: Throwable) {
            job.cancel()
            throw error
        }
        job.start()
    }

    /** The downloader announces the actual digest boundary; package verification extends that phase. */
    private suspend fun downloadAndVerify(
        asset: ZapstoreApkAsset,
        destination: File,
        generation: Long,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        var publishedStep = -1L
        val result =
            downloader.downloadVerifiedApk(
                asset = asset,
                destination = destination,
                onVerificationStarted = {
                    transitionOperation(AppSelfUpdateState.Verifying(asset), generation, onStateChanged)
                },
                onProgress = { bytesRead, totalBytes ->
                    val step = progressStep(bytesRead, totalBytes)
                    if (step != publishedStep) {
                        publishedStep = step
                        transitionOperation(
                            AppSelfUpdateState.Downloading(asset, bytesRead, totalBytes),
                            generation,
                            onStateChanged,
                        )
                    }
                },
            )
        ensureCurrentOperation(generation)
        val failure = result.exceptionOrNull()
        if (failure != null) {
            if (failure is CancellationException) throw failure
            fail(downloadFailureMessage(failure), retryable = true, onStateChanged)
            return
        }
        val trusted =
            try {
                verifyPackage(destination, asset.version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        ensureCurrentOperation(generation)
        if (!trusted) {
            fail(R.string.app_self_update_install_failed, retryable = true, onStateChanged)
            return
        }
        verifiedApkFile = destination
        val next =
            if (AppSelfUpdateInstaller.canRequestPackageInstalls(appContext)) {
                AppSelfUpdateState.Verified(asset, destination)
            } else {
                AppSelfUpdateState.PermissionRequired(asset, destination)
            }
        transitionOperation(next, generation, onStateChanged)
    }

    /** Names the cause the person can act on: a wrong file, missing storage, or a lost connection. */
    private fun downloadFailureMessage(failure: Throwable): Int =
        when (failure) {
            is AppSelfUpdateDownloader.HashMismatchException -> R.string.app_self_update_hash_mismatch
            is AppSelfUpdateDownloader.PartWriteException -> R.string.error_storage_full
            else -> R.string.app_self_update_download_failed
        }

    /** Dispatches UI state on Main and rejects canceled/replaced operations before and after callbacks. */
    private suspend fun transitionOperation(
        next: AppSelfUpdateState,
        generation: Long,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) = withContext(Dispatchers.Main.immediate) {
        ensureCurrentOperation(generation)
        transition(next, onStateChanged)
        ensureCurrentOperation(generation)
    }

    /** Blocking native work may return after cancellation; it cannot publish a late trusted/permission result. */
    private suspend fun ensureCurrentOperation(generation: Long) {
        currentCoroutineContext().ensureActive()
        if (generation != operationGeneration) throw CancellationException("Update operation replaced")
    }

    /**
     * Restart release resolution only for an explicitly retryable failure. When the release still names the
     * confirmed file, the download continues without a second confirmation.
     */
    override fun retry(
        scope: CoroutineScope,
        version: String,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        when (val current = state) {
            is AppSelfUpdateState.Error -> {
                if (current.retryable) resolve(scope, version, confirmedAsset, onStateChanged)
            }
            else -> Unit
        }
    }

    /**
     * The person's cancel: stops the operation and, unless commit ownership is claimed, deletes the kept part
     * of the confirmed download, so a later start downloads it all and asks for confirmation again.
     */
    override fun cancel(
        deleteVerifiedApk: Boolean,
        onStateChanged: ((AppSelfUpdateState) -> Unit)?,
    ) {
        if (!cancelOperation(deleteVerifiedApk, onStateChanged)) return
        val asset = confirmedAsset ?: return
        confirmedAsset = null
        AppSelfUpdatePartialDownload.discardFor(AppSelfUpdateStorage.apkFileForVersion(appContext, asset.version))
    }

    /** Returns to idle like [cancel], but keeps the confirmed asset's part, so a later start continues from it. */
    override fun dismiss(onStateChanged: (AppSelfUpdateState) -> Unit) {
        cancelOperation(deleteVerifiedApk = true, onStateChanged = onStateChanged)
    }

    /** Invalidate callbacks immediately unless commit ownership is already claimed, returning false then. */
    private fun cancelOperation(
        deleteVerifiedApk: Boolean,
        onStateChanged: ((AppSelfUpdateState) -> Unit)?,
    ): Boolean {
        val canCancel =
            synchronized(commitArbitrationLock) {
                if (committedGeneration == operationGeneration) {
                    false
                } else {
                    operationGeneration += 1
                    true
                }
            }
        if (!canCancel) return false
        activeJob?.cancel()
        activeJob = null
        AppSelfUpdateInstallCallbacks.setFailureListener(null)
        if (deleteVerifiedApk) {
            AppSelfUpdateStorage.deleteFile(verifiedApkFile)
            verifiedApkFile = null
        }
        transition(AppSelfUpdateState.Idle, onStateChanged)
        return true
    }

    /** Recheck Android permission for an already verified APK without bypassing package trust. */
    override fun refreshInstallPermission(onStateChanged: (AppSelfUpdateState) -> Unit) {
        when (val current = state) {
            is AppSelfUpdateState.PermissionRequired -> {
                if (AppSelfUpdateInstaller.canRequestPackageInstalls(appContext)) {
                    transition(
                        AppSelfUpdateState.Verified(asset = current.asset, apkFile = current.apkFile),
                        onStateChanged,
                    )
                }
            }
            else -> Unit
        }
    }

    /** Revalidates package trust and stages the APK off Main inside an owned single-flight operation. */
    override fun launchInstall(
        scope: CoroutineScope,
        context: Context,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ): Boolean {
        val (asset, apkFile) =
            when (val current = state) {
                is AppSelfUpdateState.Verified -> current.asset to current.apkFile
                is AppSelfUpdateState.PermissionRequired -> {
                    if (!AppSelfUpdateInstaller.canRequestPackageInstalls(appContext)) {
                        return false
                    }
                    current.asset to current.apkFile
                }
                else -> return false
            }
        if (!AppSelfUpdateInstaller.canRequestPackageInstalls(appContext)) {
            transition(
                AppSelfUpdateState.PermissionRequired(asset = asset, apkFile = apkFile),
                onStateChanged,
            )
            return false
        }
        val generation =
            synchronized(commitArbitrationLock) {
                if (committedGeneration == operationGeneration) return false
                operationGeneration += 1
                operationGeneration
            }
        activeJob?.cancel()
        activeJob = null
        launchOperation(scope, generation, AppSelfUpdateState.Verifying(asset), onStateChanged) {
            try {
                stageAndCommitInstall(context, asset, apkFile, generation, onStateChanged)
            } finally {
                AppSelfUpdateStorage.deleteFile(apkFile)
                if (verifiedApkFile == apkFile) verifiedApkFile = null
            }
        }
        return true
    }

    /** Re-verifies the APK and commits the PackageInstaller session on IO, then publishes the result on Main. */
    private suspend fun stageAndCommitInstall(
        context: Context,
        asset: ZapstoreApkAsset,
        apkFile: File,
        generation: Long,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        val trusted =
            try {
                withContext(Dispatchers.IO) { verifyPackage(apkFile, asset.version) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        ensureCurrentOperation(generation)
        if (!trusted) {
            failOperation(R.string.app_self_update_install_failed, generation, onStateChanged)
            return
        }
        AppSelfUpdateInstallCallbacks.setFailureListener {
            postInstallFailureOnMain(generation, onStateChanged)
        }
        var committed = false
        try {
            val job = currentCoroutineContext().job
            val shouldCommit = { job.isActive && operationGeneration == generation }
            val claimCommit = { job.isActive && claimCommitOwnership(generation, asset, onStateChanged) }
            val launched =
                try {
                    withContext(Dispatchers.IO) { installPackage(context, apkFile, shouldCommit, claimCommit) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            ensureCurrentOperation(generation)
            if (!launched) {
                failOperation(R.string.app_self_update_install_failed, generation, onStateChanged)
                return
            }
            committed = true
            transitionOperation(AppSelfUpdateState.Idle, generation, onStateChanged)
        } finally {
            releaseCommitOwnership(generation)
            if (!committed) AppSelfUpdateInstallCallbacks.setFailureListener(null)
        }
    }

    /** Returns true while the current operation has claimed non-cancellable commit ownership. */
    private fun isCommitClaimed(): Boolean =
        synchronized(commitArbitrationLock) {
            committedGeneration == operationGeneration
        }

    /** Atomically claims commit ownership for [generation] and marks the UI verifying state non-cancellable. */
    private fun claimCommitOwnership(
        generation: Long,
        asset: ZapstoreApkAsset,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ): Boolean {
        val claimed =
            synchronized(commitArbitrationLock) {
                if (operationGeneration == generation && committedGeneration == null) {
                    committedGeneration = generation
                    true
                } else {
                    false
                }
            }
        if (claimed) {
            publishNonCancellableSubmission(generation, asset, onStateChanged)
        }
        return claimed
    }

    /** Releases commit ownership once [generation] finishes submitting or fails. */
    private fun releaseCommitOwnership(generation: Long) {
        synchronized(commitArbitrationLock) {
            if (committedGeneration == generation) committedGeneration = null
        }
    }

    /** Publishes non-cancellable verifying state on Main while commit ownership is held. */
    private fun publishNonCancellableSubmission(
        generation: Long,
        asset: ZapstoreApkAsset,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        val publish = {
            val stillClaimed =
                synchronized(commitArbitrationLock) {
                    operationGeneration == generation && committedGeneration == generation
                }
            if (stillClaimed) {
                transition(AppSelfUpdateState.Verifying(asset, cancellable = false), onStateChanged)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            publish()
        } else {
            Handler(Looper.getMainLooper()).post(publish)
        }
    }

    /** Publishes a retryable failure on Main only when [generation] still owns the flow. */
    private suspend fun failOperation(
        messageRes: Int,
        generation: Long,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) = withContext(Dispatchers.Main.immediate) {
        ensureCurrentOperation(generation)
        fail(messageRes, retryable = true, onStateChanged)
    }

    /** Relays a post-confirmation receiver failure to Main if no newer update operation has started. */
    private fun postInstallFailureOnMain(
        generation: Long,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        val publish = {
            if (generation == operationGeneration && state == AppSelfUpdateState.Idle) {
                AppSelfUpdateInstallCallbacks.setFailureListener(null)
                transition(
                    AppSelfUpdateState.Error(R.string.app_self_update_install_failed, retryable = true),
                    onStateChanged,
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            publish()
        } else {
            Handler(Looper.getMainLooper()).post(publish)
        }
    }

    /** Open this application’s unknown-source permission settings; no installer action is implied. */
    override fun openInstallPermissionSettings(context: Context) {
        runCatching { context.startActivity(AppSelfUpdateInstaller.installPermissionSettingsIntent(context)) }
    }

    /** Delegate old APK and abandoned-partial cleanup to the existing storage policy. */
    override fun sweepStaleApks() {
        AppSelfUpdateStorage.sweepStaleApks(appContext)
    }

    /**
     * Remove retained update files and report the existing typed recovery category. Only the confirmed asset's
     * matching part survives, so a retry can continue it.
     */
    private fun fail(
        messageRes: Int,
        retryable: Boolean,
        onStateChanged: (AppSelfUpdateState) -> Unit,
    ) {
        AppSelfUpdateStorage.deleteFile(verifiedApkFile)
        verifiedApkFile = null
        val keepPartFor = confirmedAsset?.let { AppSelfUpdateStorage.apkFileForVersion(appContext, it.version) to it }
        AppSelfUpdateStorage.sweepStaleApks(appContext, keepPartFor = keepPartFor)
        transition(AppSelfUpdateState.Error(messageRes = messageRes, retryable = retryable), onStateChanged)
    }

    /** Publish a caller-owned phase; asynchronous operations must first pass their generation guard. */
    private fun transition(
        next: AppSelfUpdateState,
        onStateChanged: ((AppSelfUpdateState) -> Unit)?,
    ) {
        state = next
        onStateChanged?.invoke(next)
    }
}

private const val PERCENT = 100L
private const val UNKNOWN_TOTAL_STEP_BYTES = 1024L * 1024L

/**
 * The visible step [bytesRead] falls in: a whole percent, or a mebibyte when the size is unknown. The app's root
 * reads the published state, so publishing every network read would re-run it for the whole download.
 */
private fun progressStep(
    bytesRead: Long,
    totalBytes: Long?,
): Long = if (totalBytes != null) bytesRead * PERCENT / totalBytes else bytesRead / UNKNOWN_TOTAL_STEP_BYTES
