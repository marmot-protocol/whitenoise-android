package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.discardInterruptedCreatedDocument
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** [onSaved] receives the account whose key file was written, plain or encrypted. */
internal class KeyFileExport(
    internal val onSaved: (accountId: String) -> Unit = {},
) {
    internal var picking by mutableStateOf(false)
    internal var request by mutableStateOf<RequestedKeyFile?>(null)
    internal var destination by mutableStateOf<Uri?>(null)
    internal var saving by mutableStateOf(false)
    internal var feedback by mutableStateOf<KeyFileExportFeedback?>(null)

    /** The account whose save was interrupted before its provider opened; only that account sees the failure. */
    internal var interruptedOwner by mutableStateOf<KeyFileExportOwner?>(null)
    internal val saveOperation = ProfileKeyOperation()

    /** The document handed to the current save, held until the save ends or is interrupted (#4372). */
    private var admitted: AdmittedKeyFile? = null

    val idle: Boolean
        get() = !picking && destination == null && !saving

    internal fun admit(file: AdmittedKeyFile) {
        admitted = file
    }

    /**
     * Drop in-flight provider feedback on stop while retaining the picker handoff. Returns the admitted document when
     * its write never opened the provider, so the caller can discard it and report the failed save.
     */
    internal fun cancelSave(): AdmittedKeyFile? {
        // Claimed first, so a write that has not opened the provider yet can no longer open it.
        val unopened = releaseAdmitted()
        saveOperation.cancel()
        saving = false
        return unopened
    }

    /** A failed save, or a save interrupted for this same [owner], shows the save failure. */
    internal fun saveFailedFor(owner: KeyFileExportOwner?): Boolean =
        feedback == KeyFileExportFeedback.SaveFailed || (interruptedOwner != null && interruptedOwner == owner)

    internal fun clearFeedback() {
        feedback = null
        interruptedOwner = null
    }

    /** Ends the admitted save; returns its document only when no write can open it any more. */
    internal fun releaseAdmitted(): AdmittedKeyFile? = admitted?.takeIf { it.claim() }.also { admitted = null }
}

/** A picked document that either the provider write or the interruption cleanup claims, never both. */
internal class AdmittedKeyFile(
    val uri: Uri,
    val owner: KeyFileExportOwner,
) {
    private val claimed = AtomicBoolean(false)

    /** True for the first caller only: the write just before opening the provider, or the cleanup. */
    fun claim(): Boolean = claimed.compareAndSet(false, true)
}

internal enum class KeyFileExportFeedback { SaveFailed, Expired }

internal data class KeyFileExportOwner(
    val accountId: String,
    val accountRef: String?,
    val runtimeGeneration: Int,
)

internal data class RequestedKeyFile(
    val owner: KeyFileExportOwner,
    val export: PendingKeyExport,
)

internal class KeyFileExportLauncher(
    val state: KeyFileExport,
    val launch: (PendingKeyExport, String) -> Unit,
)

internal val LocalKeyFileExportLauncher = compositionLocalOf<KeyFileExportLauncher?> { null }

private fun WhiteNoiseAppState.keyFileExportOwner(): KeyFileExportOwner? =
    activeAccount
        ?.takeIf { it.localSigning && !signOutInProgress && !wipeInProgress }
        ?.let { KeyFileExportOwner(it.accountIdHex, activeAccountRef, runtimeGeneration) }

private fun WhiteNoiseAppState.keyFileExportUnlocked(): Boolean = !appLock.screenVisible && !appLock.evaluationPending

/** Owns the picker and its in-memory secret above the protected shell, which App Lock removes from composition. */
@Composable
internal fun rememberKeyFileExport(appState: WhiteNoiseAppState): KeyFileExportLauncher {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    // A saved key file retires the chat list's reminder to save that account's key (#4279).
    val state = remember(appState) { KeyFileExport(appState.privateKeyReminders::markKeySaved) }

    fun canDeliver(owner: KeyFileExportOwner): Boolean =
        appState.keyFileExportOwner() == owner &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            appState.keyFileExportUnlocked()

    val discardUnopened: (AdmittedKeyFile?) -> Unit =
        remember(appState, context, state) {
            { discardUnopenedKeyFile(appState, context, state, it) }
        }

    fun deliver() {
        deliverKeyFile(state, scope, context, appState.keyFileExportOwner(), ::canDeliver, discardUnopened)
    }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            state.picking = false
            state.destination = uri
            if (uri == null) state.request = null
            deliver()
        }

    KeyFileExportEffects(appState, state, lifecycle, discardUnopened)
    RetryKeyFileDelivery(appState, state, lifecycle, ::deliver)
    KeyFileExportFeedbackHost(appState, state, lifecycle)

    return remember(appState, state, lifecycle, exportLauncher) {
        KeyFileExportLauncher(state) launch@{ export, filename ->
            val current = appState.keyFileExportOwner() ?: return@launch
            if (!state.idle || !canDeliver(current)) return@launch
            state.request = RequestedKeyFile(current, export)
            state.picking = true
            if (runCatching { exportLauncher.launch(filename) }.isFailure) {
                state.picking = false
                state.request = null
                state.feedback = KeyFileExportFeedback.SaveFailed
            }
        }
    }
}

/** Isolates lifecycle-state observation so root WhiteNoiseApp never recomposes on STARTED/RESUMED transitions. */
@Composable
@Suppress("FunctionNaming")
private fun KeyFileExportFeedbackHost(
    appState: WhiteNoiseAppState,
    state: KeyFileExport,
    lifecycle: Lifecycle,
) {
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    if (appState.keyFileExportUnlocked() && lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
        val dismiss = state::clearFeedback
        ProfileKeyFeedbackDialogs(
            nativeExportError = null,
            shareErrorDialog = false,
            saveErrorDialog = state.saveFailedFor(appState.keyFileExportOwner()),
            expiredExportDialog = state.feedback == KeyFileExportFeedback.Expired,
            onNativeErrorDismiss = {},
            onShareErrorDismiss = {},
            onSaveErrorDismiss = dismiss,
            onExpiryDismiss = dismiss,
        )
    }
}

/** An admitted document that was never opened stays empty; drop it and tell the same unlocked owner (#4372). */
private fun discardUnopenedKeyFile(
    appState: WhiteNoiseAppState,
    context: Context,
    state: KeyFileExport,
    file: AdmittedKeyFile?,
) {
    file ?: return
    appState.launchMutation { discardInterruptedCreatedDocument(context, file.uri) }
    state.interruptedOwner = file.owner
}

/** Observe the returned URI, Activity and App Lock from the export host's lifetime. */
@Composable
@Suppress("FunctionNaming")
private fun RetryKeyFileDelivery(
    appState: WhiteNoiseAppState,
    state: KeyFileExport,
    lifecycle: Lifecycle,
    deliver: () -> Unit,
) {
    LaunchedEffect(appState, state, lifecycle) {
        combine(
            lifecycle.currentStateFlow,
            snapshotFlow { state.destination?.takeIf { appState.keyFileExportUnlocked() } },
        ) { lifecycleState, destination ->
            destination?.takeIf { lifecycleState.isAtLeast(Lifecycle.State.STARTED) }
        }.collect { destination ->
            if (destination != null) deliver()
        }
    }
}

private fun deliverKeyFile(
    state: KeyFileExport,
    scope: CoroutineScope,
    context: Context,
    owner: KeyFileExportOwner?,
    canDeliver: (KeyFileExportOwner) -> Boolean,
    discardUnopened: (AdmittedKeyFile?) -> Unit,
) {
    val uri = state.destination ?: return
    val request = state.request
    when {
        request == null || request.owner != owner || request.export.isExpired() -> {
            state.request = null
            state.destination = null
            state.feedback = KeyFileExportFeedback.Expired
            scope.launch { discardInterruptedCreatedDocument(context, uri) }
        }
        canDeliver(request.owner) -> {
            state.request = null
            state.destination = null
            saveExport(state, scope, context, AdmittedKeyFile(uri, request.owner), request, canDeliver, discardUnopened)
        }
    }
}

private fun saveExport(
    state: KeyFileExport,
    scope: CoroutineScope,
    context: Context,
    file: AdmittedKeyFile,
    request: RequestedKeyFile,
    canDeliver: (KeyFileExportOwner) -> Boolean,
    discardUnopened: (AdmittedKeyFile?) -> Unit,
) {
    state.saving = true
    state.admit(file)
    val started =
        state.saveOperation.start(
            scope = scope,
            canDeliver = { canDeliver(request.owner) },
            load = {
                var opened = false
                val saved =
                    writeKeyExport(request.export.content) {
                        opened = file.claim()
                        if (opened) context.contentResolver.openOutputStream(file.uri) else null
                    }
                // Only a write that reported failure cleans up here. Stop during the write leaves the document alone:
                // the provider may still be committing it. An unopened document belongs to discardUnopened.
                if (opened && !saved) discardInterruptedCreatedDocument(context, file.uri)
                saved
            },
            onResult = { saved ->
                if (saved) {
                    state.onSaved(request.owner.accountId)
                } else {
                    state.feedback = KeyFileExportFeedback.SaveFailed
                }
            },
            onFinished = {
                state.saving = false
                discardUnopened(state.releaseAdmitted())
            },
        )
    if (!started) {
        state.saving = false
        discardUnopened(state.releaseAdmitted())
    }
}

@Composable
@Suppress("FunctionNaming")
private fun KeyFileExportEffects(
    appState: WhiteNoiseAppState,
    state: KeyFileExport,
    lifecycle: Lifecycle,
    discardUnopened: (AdmittedKeyFile?) -> Unit,
) {
    val context = LocalContext.current
    val owner = appState.keyFileExportOwner()
    LaunchedEffect(state, state.request) {
        val request = state.request ?: return@LaunchedEffect
        // The authorization uses real elapsed time, independently of the composition frame clock.
        withContext(Dispatchers.Default) { delay(request.export.remainingMillis()) }
        if (state.request === request) state.request = null
    }
    LaunchedEffect(state, owner) {
        if (state.request?.owner != owner) state.request = null
        discardUnopened(state.cancelSave())
        state.clearFeedback()
    }
    DisposableEffect(state, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) discardUnopened(state.cancelSave())
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            discardUnopened(state.cancelSave())
            state.request = null
            val uri = state.destination
            if (uri != null) appState.launchMutation { discardInterruptedCreatedDocument(context, uri) }
        }
    }
}
