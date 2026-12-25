package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.useClosingOffMain
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentDownloadWorkState
import dev.ipf.whitenoise.android.state.AttachmentInstallerHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentInstallerHandoffRequest
import dev.ipf.whitenoise.android.state.AttachmentReferenceNotReadyException
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentDownloadWorkState
import dev.ipf.whitenoise.android.state.downloadAttachmentPlaintextSource
import dev.ipf.whitenoise.android.state.isTransientAttachmentDownloadFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File

private data class InstallerArtifact(
    val file: File,
    val mediaType: String,
    val fileName: String,
    val removalFence: AttachmentRemovalFence,
)

private sealed interface InstallerArtifactAttempt {
    data class Ready(
        val artifact: InstallerArtifact,
    ) : InstallerArtifactAttempt

    data object RetryFromDurableWork : InstallerArtifactAttempt

    data object UnsupportedPackage : InstallerArtifactAttempt

    data object StorageFull : InstallerArtifactAttempt

    data object TerminalFailure : InstallerArtifactAttempt
}

private class InstallerDispatchDeferredException : IllegalStateException("installer dispatch deferred")

private data class InstallerHandoffMessages(
    val couldntOpen: String,
    val noInstaller: String,
    val permissionDenied: String,
    val permissionUnavailable: String,
    val installUnsupported: String,
    val invalidPackage: String,
)

private sealed interface InstallerDispatchOutcome {
    data class Completed(
        val result: OpenAttachmentResult,
    ) : InstallerDispatchOutcome

    data class Failed(
        val cause: Throwable,
    ) : InstallerDispatchOutcome

    data object Deferred : InstallerDispatchOutcome

    data object NotClaimed : InstallerDispatchOutcome
}

/**
 * App-shell owner for a received APK tap. It survives chat navigation, waits
 * for verified materialization, and claims the persisted request only while
 * White Noise is foreground and the Activity is RESUMED.
 */
@Composable
internal fun attachmentInstallerHandoffEffect(appState: WhiteNoiseAppState) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val openAttachment = rememberAttachmentOpener()
    val messages =
        InstallerHandoffMessages(
            couldntOpen = stringResource(R.string.media_couldnt_open),
            noInstaller = stringResource(R.string.media_apk_no_installer),
            permissionDenied = stringResource(R.string.media_apk_permission_denied),
            permissionUnavailable = stringResource(R.string.media_apk_permission_unavailable),
            installUnsupported = stringResource(R.string.media_apk_install_unsupported),
            invalidPackage = stringResource(R.string.media_apk_invalid),
        )
    val coordinator = appState.attachmentInstallerHandoffs

    LaunchedEffect(appState, coordinator.revision, lifecycleOwner) {
        processInstallerHandoff(
            context = context,
            lifecycle = lifecycleOwner.lifecycle,
            appState = appState,
            openAttachment = openAttachment,
            messages = messages,
        )
    }
}

/** Resolves, lifecycle-gates, claims, and reports one persisted installer handoff. */
private suspend fun processInstallerHandoff(
    context: Context,
    lifecycle: Lifecycle,
    appState: WhiteNoiseAppState,
    openAttachment: AttachmentOpener,
    messages: InstallerHandoffMessages,
) {
    val coordinator = appState.attachmentInstallerHandoffs
    coordinator.pending()?.let { request ->
        val reference = appState.resolveAttachmentReference(request.transfer)
        if (reference != null && isSplitAndroidPackageFileName(reference.fileName)) {
            if (coordinator.consume(request)) appState.present(messages.installUnsupported)
            return
        }
        coordinator.ensureTransfer(request)
        var acquiredFile: File? = null
        try {
            val outcome =
                awaitInstallerArtifact(context, appState, request) { file ->
                    if (acquiredFile !== file) acquiredFile.releaseHandoffIfUndispatched()
                    acquiredFile = file
                }
            when (outcome) {
                is InstallerArtifactAttempt.Ready -> {
                    if (lifecycle.awaitResumedOrDestroyed()) {
                        val dispatch =
                            dispatchInstallerHandoff(
                                lifecycle,
                                coordinator,
                                request,
                                outcome.artifact,
                                openAttachment,
                            )
                        reportInstallerDispatch(appState, dispatch, messages)
                    }
                }
                InstallerArtifactAttempt.RetryFromDurableWork -> Unit
                InstallerArtifactAttempt.UnsupportedPackage -> {
                    if (coordinator.consume(request)) appState.present(messages.installUnsupported)
                }
                InstallerArtifactAttempt.StorageFull,
                InstallerArtifactAttempt.TerminalFailure,
                -> {
                    val storageFull = outcome == InstallerArtifactAttempt.StorageFull
                    if (coordinator.consume(request)) presentUnavailableFile(appState, storageFull)
                }
            }
        } finally {
            acquiredFile.releaseHandoffIfUndispatched()
        }
    }
}

/** Reports the accepted launch result or a failure restored for the next owner. */
private fun reportInstallerDispatch(
    appState: WhiteNoiseAppState,
    outcome: InstallerDispatchOutcome,
    messages: InstallerHandoffMessages,
) {
    when (outcome) {
        is InstallerDispatchOutcome.Completed -> presentInstallerOutcome(appState, outcome.result, messages)
        is InstallerDispatchOutcome.Failed -> {
            if (BuildConfig.DEBUG) {
                Log.w(INSTALLER_HANDOFF_TAG, "installer_handoff_launch_failed", outcome.cause)
            } else {
                Log.w(INSTALLER_HANDOFF_TAG, "installer_handoff_launch_failed")
            }
            appState.present(messages.couldntOpen, copyable = true)
        }
        InstallerDispatchOutcome.Deferred,
        InstallerDispatchOutcome.NotClaimed,
        -> Unit
    }
}

/** Claims immediately before invoking the permission-aware Android launcher. */
private suspend fun dispatchInstallerHandoff(
    lifecycle: Lifecycle,
    coordinator: AttachmentInstallerHandoffCoordinator,
    request: AttachmentInstallerHandoffRequest,
    artifact: InstallerArtifact,
    openAttachment: AttachmentOpener,
): InstallerDispatchOutcome {
    var openResult: OpenAttachmentResult? = null
    val dispatchAttempt =
        runCatchingCancellable {
            claimAndDispatchAttachmentOpen(
                claim = { coordinator.claim(request) },
                restore = { coordinator.restore(request) },
                dispatch = { claim ->
                    val result =
                        openAttachment(
                            artifact.file,
                            artifact.mediaType,
                            artifact.fileName,
                            InstallerPermissionPersistence(
                                claim = claim,
                                begin = { coordinator.beginInstallPermission(request) },
                                finish = { coordinator.finishInstallPermission(request) },
                                abandon = { coordinator.abandonInstallPermission(request) },
                            ),
                            AttachmentDispatchGuard(
                                canDispatch = {
                                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                        coordinator.canDispatch(request)
                                },
                                removalFence = artifact.removalFence,
                            ),
                        )
                    if (result == OpenAttachmentResult.DestinationNotVisible) {
                        throw InstallerDispatchDeferredException()
                    }
                    openResult = result
                },
            )
        }
    val failure = dispatchAttempt.exceptionOrNull()
    return when {
        failure is InstallerDispatchDeferredException -> InstallerDispatchOutcome.Deferred
        failure != null -> InstallerDispatchOutcome.Failed(failure)
        dispatchAttempt.getOrThrow() -> InstallerDispatchOutcome.Completed(checkNotNull(openResult))
        else -> InstallerDispatchOutcome.NotClaimed
    }
}

/** Maps deterministic platform outcomes to the existing localized attachment errors. */
private fun presentInstallerOutcome(
    appState: WhiteNoiseAppState,
    result: OpenAttachmentResult,
    messages: InstallerHandoffMessages,
) {
    when (result) {
        OpenAttachmentResult.Opened -> Unit
        OpenAttachmentResult.NoInstaller -> appState.present(messages.noInstaller)
        OpenAttachmentResult.InstallPermissionDenied,
        OpenAttachmentResult.InstallPermissionRequired,
        -> appState.present(messages.permissionDenied)
        OpenAttachmentResult.InstallPermissionUnavailable -> {
            appState.present(messages.permissionUnavailable, copyable = true)
        }
        OpenAttachmentResult.InstallUnsupported -> appState.present(messages.installUnsupported)
        OpenAttachmentResult.InvalidPackage -> appState.present(messages.invalidPackage)
        OpenAttachmentResult.SaveOnly -> appState.present(R.string.verified_attachment_save_only)
        OpenAttachmentResult.NoHandler,
        OpenAttachmentResult.MissingArtifact,
        OpenAttachmentResult.SecurityFailure,
        OpenAttachmentResult.Error,
        -> appState.present(messages.couldntOpen, copyable = true)
        OpenAttachmentResult.DestinationNotVisible -> Unit
    }
}

/** Joins the immediate transfer, then lets durable work own transient retries. */
private suspend fun awaitInstallerArtifact(
    context: Context,
    appState: WhiteNoiseAppState,
    request: AttachmentInstallerHandoffRequest,
    onAcquired: (File) -> Unit = {},
): InstallerArtifactAttempt {
    val immediate = materializeInstallerArtifact(context, appState, request, onAcquired)
    if (immediate != InstallerArtifactAttempt.RetryFromDurableWork) return immediate

    val workState =
        attachmentDownloadWorkState(context, request.transfer) {
            appState.attachmentInstallerHandoffs.hasInteractiveTransfer(request)
        }
    return appState.mediaCacheRevision
        .combine(workState) { _, state -> state }
        .map { state ->
            val cachedAttempt =
                if (appState.hasCachedAttachmentAfterHydration(request.transfer)) {
                    materializeInstallerArtifact(context, appState, request, onAcquired)
                } else {
                    null
                }
            when (cachedAttempt) {
                is InstallerArtifactAttempt.Ready -> cachedAttempt
                InstallerArtifactAttempt.UnsupportedPackage,
                InstallerArtifactAttempt.StorageFull,
                InstallerArtifactAttempt.TerminalFailure,
                -> cachedAttempt
                InstallerArtifactAttempt.RetryFromDurableWork,
                null,
                ->
                    if (state == AttachmentDownloadWorkState.Finished) {
                        InstallerArtifactAttempt.TerminalFailure
                    } else {
                        null
                    }
            }
        }.filterNotNull()
        .first()
}

/** Resolves metadata from MDK and publishes a reusable private FileProvider source. */
@Suppress("MissingUseCall") // materializeDocumentAttachmentSource closes the resolved source via .use.
private suspend fun materializeInstallerArtifact(
    context: Context,
    appState: WhiteNoiseAppState,
    request: AttachmentInstallerHandoffRequest,
    onAcquired: (File) -> Unit = {},
): InstallerArtifactAttempt {
    val reference =
        appState.resolveAttachmentReference(request.transfer)
    return when {
        reference == null -> InstallerArtifactAttempt.RetryFromDurableWork
        reference.sourceEpoch != request.sourceEpoch -> InstallerArtifactAttempt.TerminalFailure
        !isAndroidPackageOpenCandidate(reference.mediaType, reference.fileName) -> {
            InstallerArtifactAttempt.TerminalFailure
        }
        isSplitAndroidPackageFileName(reference.fileName) -> {
            InstallerArtifactAttempt.UnsupportedPackage
        }
        else ->
            runCatchingCancellable {
                val removalFence =
                    captureAttachmentRemovalFence(request.transfer.messageIdHex, reference.ciphertextSha256)
                val file =
                    acquireOrMaterializeInstallerFile(context, appState, request, reference, removalFence)
                        .also(onAcquired)
                InstallerArtifact(file, reference.mediaType, reference.fileName, removalFence)
            }.fold(
                onSuccess = { artifact -> InstallerArtifactAttempt.Ready(artifact) },
                onFailure = { failure -> installerArtifactFailure(failure) },
            )
    }
}

/** Acquires an MDK handoff lease for an APK install, falling back to legacy staging if MDK lacks a retained body. */
@Suppress("MissingUseCall") // materializeDocumentAttachmentSource closes the resolved source via .use.
private suspend fun acquireOrMaterializeInstallerFile(
    context: Context,
    appState: WhiteNoiseAppState,
    request: AttachmentInstallerHandoffRequest,
    reference: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
    removalFence: AttachmentRemovalFence,
): File {
    val handoff =
        acquireAttachmentHandoffForTransfer(
            appState = appState,
            transfer = request.transfer,
            reference = reference,
            messageFenceGeneration = removalFence.generation,
            isStillWanted = removalFence::isCurrent,
            downloadIfMissing = {
                appState
                    .downloadAttachmentPlaintextSource(
                        request = request.transfer,
                        reference = reference,
                        priority = AttachmentDownloadPriority.Interactive,
                        persistInteractiveIntent = false,
                        requireVerification = true,
                    ).useClosingOffMain { }
            },
        )
    if (handoff != null) return AttachmentHandoffFile(handoff)
    return materializeDocumentAttachmentSource(
        context = context,
        accountRef = request.transfer.accountRef,
        messageIdHex = request.transfer.messageIdHex,
        attachmentIndex = request.transfer.attachmentIndex,
        reference = reference,
        ownership =
            dev.ipf.whitenoise.android.media.SharedMediaOwnership(
                request.transfer.accountRef,
                request.transfer.groupIdHex,
                request.transfer.sourceMessageIdHex ?: request.transfer.messageIdHex,
            ),
        requireVerification = true,
        resolveSource = {
            appState.downloadAttachmentPlaintextSource(
                request = request.transfer,
                reference = reference,
                priority = AttachmentDownloadPriority.Interactive,
                persistInteractiveIntent = false,
                requireVerification = true,
            )
        },
    )
}

/** Keeps only reference-readiness and conservative network failures retryable, and tells a full disk apart. */
private fun installerArtifactFailure(failure: Throwable): InstallerArtifactAttempt =
    when {
        failure is MarmotKitException.StorageFull -> InstallerArtifactAttempt.StorageFull
        failure is AttachmentReferenceNotReadyException ||
            isTransientAttachmentDownloadFailure(failure) -> InstallerArtifactAttempt.RetryFromDurableWork
        else -> InstallerArtifactAttempt.TerminalFailure
    }

private const val INSTALLER_HANDOFF_TAG = "AttachmentInstaller"
