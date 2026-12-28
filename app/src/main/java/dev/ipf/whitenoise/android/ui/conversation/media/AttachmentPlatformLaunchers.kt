package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import dev.ipf.whitenoise.android.state.AttachmentOpenIntentClaim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Saves through a chosen destination, checking ownership before and after the write. */
@Stable
internal fun interface DocumentSaveFallback {
    suspend operator fun invoke(
        source: File,
        fileName: String,
        mediaType: String,
        beforePublish: () -> Unit,
    )
}

/** Optional capability on [DocumentSaveFallback] to report a revoked or removed chosen folder before picking anew. */
internal interface FolderAwareDocumentSaveFallback : DocumentSaveFallback {
    fun reportFolderUnavailable()
}
private typealias ExternalAttachmentOpen = suspend (File, String, String) -> OpenAttachmentResult
internal typealias AttachmentOpener =
    suspend (File, String, String, InstallerPermissionPersistence?, AttachmentDispatchGuard?) -> OpenAttachmentResult
private typealias InstallPermissionRequester = suspend () -> Boolean

internal data class InstallerPermissionPersistence(
    val claim: AttachmentOpenIntentClaim,
    val begin: suspend () -> Boolean,
    val finish: suspend () -> Boolean,
    val abandon: () -> Unit,
)

/** Rechecks the originating UI and source message lifetime at the exact platform-activity dispatch boundary. */
internal data class AttachmentDispatchGuard(
    val canDispatch: () -> Boolean,
    val onPlatformDispatchStarted: () -> Unit = {},
    val onPlatformDispatchResult: (OpenAttachmentResult) -> Unit = {},
    val removalFence: AttachmentRemovalFence? = null,
) {
    /** True only while both the originating surface and the source message remain current. */
    fun allowsDispatch(): Boolean = canDispatch() && removalFence?.isCurrent() != false
}

/** User dismissed the destination picker; unlike parent cancellation, a batch may continue. */
internal class DocumentDestinationCancelledException : CancellationException("document destination cancelled")

/**
 * Opens an attachment after confirming ordinary non-installable handoffs with the verified file type, and for
 * Zapstore APKs resumes the same tap after the per-source package-install permission screen returns.
 */
@Composable
internal fun rememberAttachmentOpener(): AttachmentOpener {
    val context = LocalContext.current
    val settings = LocalExternalOpenSettings.current
    val confirmExternalOpen = rememberExternalAttachmentOpenConfirmation()
    val requestInstallPermission =
        rememberStartActivityForResult { _ ->
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        }
    return remember(context, settings, confirmExternalOpen, requestInstallPermission) {
        { source, mediaType, fileName, persistence, dispatchGuard ->
            try {
                val decision = confirmExternalOpen(source, mediaType, fileName, dispatchGuard)
                if (decision == OpenDecision.Cancel) {
                    OpenAttachmentResult.DestinationNotVisible
                } else {
                    val open: ExternalAttachmentOpen = { requestedSource, requestedMediaType, requestedFileName ->
                        openAttachmentExternally(
                            context,
                            requestedSource,
                            requestedMediaType,
                            requestedFileName,
                            dispatchGuard = dispatchGuard,
                        ).also { result ->
                            if (decision == OpenDecision.OpenAndRemember && result == OpenAttachmentResult.Opened) {
                                withContext(Dispatchers.Main.immediate) { settings?.updateAskBeforeOpeningFiles(false) }
                            }
                        }
                    }
                    val requestPermission: InstallPermissionRequester = {
                        requestInstallPermission(androidPackageInstallPermissionIntent(context))
                    }
                    if (persistence == null) {
                        openAttachmentWithInstallerPermission(
                            source = source,
                            mediaType = mediaType,
                            fileName = fileName,
                            open = open,
                            requestInstallPermission = requestPermission,
                        )
                    } else {
                        openAttachmentWithPersistedInstallerPermission(
                            source = source,
                            mediaType = mediaType,
                            fileName = fileName,
                            open = open,
                            requestInstallPermission = requestPermission,
                            persistence = persistence,
                        )
                    }
                }
            } finally {
                source.releaseHandoffIfUndispatched()
            }
        }
    }
}

internal suspend fun openAttachmentWithInstallerPermission(
    source: File,
    mediaType: String,
    fileName: String,
    open: suspend (File, String, String) -> OpenAttachmentResult,
    requestInstallPermission: suspend () -> Boolean,
): OpenAttachmentResult {
    val initial = open(source, mediaType, fileName)
    return if (initial == OpenAttachmentResult.InstallPermissionRequired) {
        openAfterInstallerPermission(source, mediaType, fileName, open, requestInstallPermission)
    } else {
        initial
    }
}

private suspend fun openAfterInstallerPermission(
    source: File,
    mediaType: String,
    fileName: String,
    open: ExternalAttachmentOpen,
    requestInstallPermission: InstallPermissionRequester,
): OpenAttachmentResult {
    AttachmentPlaintextCache.protectPublicationFile(source)
    return try {
        requestInstallerPermissionFailure(requestInstallPermission)
            ?: open(source, mediaType, fileName)
    } finally {
        AttachmentPlaintextCache.unprotectPublicationFile(source)
    }
}

/**
 * Permission-aware opener for a persisted conversation tap. A fresh claim is
 * moved to a durable Settings handoff before White Noise leaves the foreground.
 * A claim recovered after process recreation only rechecks permission: denial
 * is reported instead of reopening Settings in a loop.
 */
internal suspend fun openAttachmentWithPersistedInstallerPermission(
    source: File,
    mediaType: String,
    fileName: String,
    open: ExternalAttachmentOpen,
    requestInstallPermission: suspend () -> Boolean,
    persistence: InstallerPermissionPersistence,
): OpenAttachmentResult {
    val initial = open(source, mediaType, fileName)
    return when {
        initial != OpenAttachmentResult.InstallPermissionRequired -> initial
        persistence.claim == AttachmentOpenIntentClaim.InstallPermissionRecovery -> {
            OpenAttachmentResult.InstallPermissionDenied
        }
        else -> {
            check(persistence.begin()) { "installer permission handoff could not be persisted" }
            AttachmentPlaintextCache.protectPublicationFile(source)
            var permissionRequestActive = true
            try {
                val permissionFailure = requestInstallerPermissionFailure(requestInstallPermission)
                check(persistence.finish()) { "installer permission handoff could not be completed" }
                permissionRequestActive = false
                permissionFailure ?: open(source, mediaType, fileName)
            } catch (cancellation: CancellationException) {
                persistence.abandon()
                permissionRequestActive = false
                throw cancellation
            } finally {
                if (permissionRequestActive) persistence.abandon()
                AttachmentPlaintextCache.unprotectPublicationFile(source)
            }
        }
    }
}

private suspend fun requestInstallerPermissionFailure(request: InstallPermissionRequester): OpenAttachmentResult? =
    try {
        if (request()) null else OpenAttachmentResult.InstallPermissionDenied
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: ActivityNotFoundException) {
        OpenAttachmentResult.InstallPermissionUnavailable
    } catch (_: SecurityException) {
        OpenAttachmentResult.SecurityFailure
    } catch (_: RuntimeException) {
        OpenAttachmentResult.InstallPermissionUnavailable
    }

internal fun androidPackageInstallPermissionIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${context.packageName}"),
    )

/**
 * Saves [source] according to the user's explicit document destination setting (#5166):
 * - Default Downloads: writes to `Download/White Noise` via MediaStore and falls back to [fallback]
 *   if MediaStore fails.
 * - Chosen folder: writes directly into the persisted SAF folder; if access was revoked or the folder was removed,
 *   reports the outcome and opens [fallback] without silently writing plaintext to Downloads.
 * - Ask each time: opens [fallback] directly without attempting MediaStore Downloads.
 *
 * [beforePublish] throws once the save has lost its owner and runs at every publish and picker boundary.
 */
@Suppress("LongParameterList")
internal suspend fun saveDocumentWithFallback(
    context: Context,
    source: File,
    fileName: String,
    mediaType: String,
    fallback: DocumentSaveFallback?,
    beforePublish: () -> Unit,
    destinationPreference: DocumentSaveDestinationPreference? = null,
    onFolderUnavailable: (() -> Unit)? = null,
    treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
): Boolean {
    val name = source.documentVerification?.exportFileName ?: fileName
    val type = source.documentVerification?.exportMime ?: mediaType
    val resolvedPreference =
        destinationPreference ?: withContext(Dispatchers.IO) { DocumentSaveDestinationPreferences.read(context) }
    val reportFolderUnavailable = {
        onFolderUnavailable?.invoke()
            ?: (fallback as? FolderAwareDocumentSaveFallback)?.reportFolderUnavailable()
        Unit
    }
    return when (resolvedPreference.mode) {
        DocumentSaveDestinationMode.DEFAULT_DOWNLOADS ->
            saveDocumentToDefaultDownloadsOrFallback(
                context = context,
                source = source,
                fileName = name,
                mediaType = type,
                fallback = fallback,
                beforePublish = beforePublish,
            )
        DocumentSaveDestinationMode.ASK_EACH_TIME -> {
            val selectDestination =
                fallback ?: throw AttachmentSaveException(AttachmentSaveStage.DOCUMENT_DESTINATION_OPEN)
            beforePublish()
            selectDestination(source, name, type, beforePublish)
            true
        }
        DocumentSaveDestinationMode.CHOSEN_FOLDER ->
            saveDocumentToChosenFolderOrPrompt(
                context = context,
                treeUri = resolvedPreference.parsedFolderTreeUri,
                source = source,
                fileName = name,
                mediaType = type,
                fallback = fallback,
                beforePublish = beforePublish,
                reportFolderUnavailable = reportFolderUnavailable,
                treeAccess = treeAccess,
            )
    }
}

@Suppress("LongParameterList")
private suspend fun saveDocumentToDefaultDownloadsOrFallback(
    context: Context,
    source: File,
    fileName: String,
    mediaType: String,
    fallback: DocumentSaveFallback?,
    beforePublish: () -> Unit,
): Boolean =
    try {
        withContext(Dispatchers.IO) {
            saveDocumentToDownloads(
                context = context,
                source = source,
                fileName = fileName,
                mediaType = mediaType,
                beforePublish = beforePublish,
            )
        }
    } catch (failure: AttachmentSaveException) {
        val selectDestination = fallback ?: throw failure
        // A source revoked while Downloads failed must not reopen the save through the picker.
        beforePublish()
        selectDestination(source, fileName, mediaType, beforePublish)
        true
    }

@Suppress("LongParameterList")
private suspend fun saveDocumentToChosenFolderOrPrompt(
    context: Context,
    treeUri: Uri?,
    source: File,
    fileName: String,
    mediaType: String,
    fallback: DocumentSaveFallback?,
    beforePublish: () -> Unit,
    reportFolderUnavailable: () -> Unit,
    treeAccess: DocumentTreeAccess,
): Boolean {
    if (treeUri == null) {
        return promptAfterUnavailableFolder(
            source = source,
            fileName = fileName,
            mediaType = mediaType,
            fallback = fallback,
            beforePublish = beforePublish,
            reportFolderUnavailable = reportFolderUnavailable,
            cause = DocumentFolderUnavailableException(),
        )
    }
    return try {
        withContext(Dispatchers.IO) {
            saveDocumentToChosenFolder(
                context = context,
                treeUri = treeUri,
                source = source,
                fileName = fileName,
                mediaType = mediaType,
                beforePublish = beforePublish,
                treeAccess = treeAccess,
            )
        }
        true
    } catch (unavailable: DocumentFolderUnavailableException) {
        promptAfterUnavailableFolder(
            source = source,
            fileName = fileName,
            mediaType = mediaType,
            fallback = fallback,
            beforePublish = beforePublish,
            reportFolderUnavailable = reportFolderUnavailable,
            cause = unavailable,
        )
    }
}

@Suppress("LongParameterList")
private suspend fun promptAfterUnavailableFolder(
    source: File,
    fileName: String,
    mediaType: String,
    fallback: DocumentSaveFallback?,
    beforePublish: () -> Unit,
    reportFolderUnavailable: () -> Unit,
    cause: DocumentFolderUnavailableException,
): Boolean {
    beforePublish()
    reportFolderUnavailable()
    val selectDestination = fallback ?: throw cause
    beforePublish()
    selectDestination(source, fileName, mediaType, beforePublish)
    return true
}

@Composable
private fun <T> rememberStartActivityForResult(mapResult: (ActivityResult) -> T): suspend (Intent) -> T {
    val currentMapResult = rememberUpdatedState(mapResult)
    val pending = remember { AtomicReference<kotlinx.coroutines.CancellableContinuation<T>?>(null) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val continuation = pending.getAndSet(null) ?: return@rememberLauncherForActivityResult
            if (continuation.isActive) continuation.resume(currentMapResult.value(result))
        }
    DisposableEffect(pending) {
        onDispose {
            pending.getAndSet(null)?.cancel()
        }
    }
    return remember(launcher, pending) {
        { intent ->
            suspendCancellableCoroutine { continuation ->
                if (!pending.compareAndSet(null, continuation)) {
                    continuation.resumeWithException(
                        IllegalStateException("another platform activity request is already pending"),
                    )
                    return@suspendCancellableCoroutine
                }
                continuation.invokeOnCancellation {
                    pending.compareAndSet(continuation, null)
                }
                try {
                    launcher.launch(intent)
                } catch (failure: ActivityNotFoundException) {
                    pending.compareAndSet(continuation, null)
                    if (continuation.isActive) continuation.resumeWithException(failure)
                } catch (failure: SecurityException) {
                    pending.compareAndSet(continuation, null)
                    if (continuation.isActive) continuation.resumeWithException(failure)
                } catch (failure: IllegalStateException) {
                    pending.compareAndSet(continuation, null)
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
            }
        }
    }
}
