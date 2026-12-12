@file:Suppress("FunctionNaming", "MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.group

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ConversationMarkdownTranscript
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarkdownTranscriptScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.exportConversationMarkdownTranscriptFile
import dev.ipf.whitenoise.android.state.markdownTranscriptScope
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.conversation.media.discardInterruptedCreatedDocument
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal const val CHAT_INFO_SAVE_MARKDOWN_TRANSCRIPT_TAG = "chat_info.save_markdown_transcript"

/**
 * User-facing Chat Details row that confirms history scope and unencrypted plaintext output before
 * opening Android's document picker to save a readable Markdown transcript (#5161).
 */
@Composable
internal fun MarkdownTranscriptAction(
    context: SettingsRowContext,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    conversationTitle: String,
) {
    val accountAvailable = appState.activeAccountRef != null
    val saveAction = rememberMarkdownTranscriptSave(appState, controller, conversationTitle)
    val ownerKey = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    var confirmOpen by remember(ownerKey) { mutableStateOf(false) }
    val scope = remember(confirmOpen, controller.timeline) { controller.markdownTranscriptScope() }

    MarkdownTranscriptActionRow(
        context = context,
        busy = saveAction.busy,
        enabled = accountAvailable && !saveAction.busy,
        onClick = { confirmOpen = true },
    )
    if (confirmOpen) {
        MarkdownTranscriptConfirmDialog(
            ownerKey = ownerKey,
            scope = scope,
            confirmEnabled = accountAvailable && !saveAction.busy,
            onConfirm = {
                confirmOpen = false
                saveAction.save()
            },
            onDismiss = { confirmOpen = false },
        )
    }
}

/** Settings row for saving a readable Markdown transcript, showing a preparing subtitle while busy. */
@Composable
internal fun MarkdownTranscriptActionRow(
    context: SettingsRowContext,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    SettingsAction(
        context = context,
        title = stringResource(R.string.save_markdown_transcript),
        subtitle = if (busy) stringResource(R.string.saving_markdown_transcript) else null,
        explanation = stringResource(R.string.explanation_chat_info_save_markdown_transcript),
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.testTag(CHAT_INFO_SAVE_MARKDOWN_TRANSCRIPT_TAG),
        leading = { DangerLeading(icon = R.drawable.ic_description, inProgress = busy) },
    )
}

/** Pre-save confirmation explaining the included visible range and that the Markdown file is unencrypted. */
@Composable
internal fun MarkdownTranscriptConfirmDialog(
    ownerKey: Any,
    scope: MarkdownTranscriptScope,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val message =
        if (scope.oldestDateLabel != null && scope.newestDateLabel != null) {
            stringResource(
                R.string.save_markdown_transcript_confirm_range,
                scope.oldestDateLabel,
                scope.newestDateLabel,
            )
        } else {
            stringResource(R.string.save_markdown_transcript_confirm_stored)
        }
    ConfirmDialog(
        ownerKey = ownerKey,
        title = stringResource(R.string.save_markdown_transcript_confirm_title),
        message = message,
        confirmLabel = stringResource(R.string.save_markdown_transcript_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmEnabled = confirmEnabled,
    )
}

/**
 * Binds Android's Markdown CreateDocument result to its requesting account, runtime, and chat owner.
 * Reuses [saveConversationTranscript] so cancellation, denied writes, and account switches clean up safely.
 */
@Composable
internal fun rememberMarkdownTranscriptSave(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    conversationTitle: String,
): ConversationTranscriptSaveAction {
    val context = LocalContext.current
    val requests = remember { TranscriptSaveRequests() }
    val latestTitle = rememberUpdatedState(conversationTitle)
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    val groupId = controller.group.groupIdHex
    val origin = "$runtimeGeneration:$accountRef:$groupId"
    var pendingOrigin by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingAccount by rememberSaveable { mutableStateOf<String?>(null) }
    var resultReady by rememberSaveable { mutableStateOf(false) }
    var acceptedDestination by rememberSaveable { mutableStateOf<String?>(null) }
    val owner =
        rememberMarkdownTranscriptOwner(appState, controller, latestTitle, accountRef, runtimeGeneration, groupId)
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
            if (pendingOrigin != null && !resultReady) {
                acceptedDestination = uri?.toString()
                resultReady = true
            }
        }
    LaunchedEffect(resultReady, appState.appLock.screenVisible, origin) {
        if (!resultReady || appState.appLock.screenVisible) return@LaunchedEffect
        settleMarkdownTranscriptResult(
            context,
            appState,
            requests,
            groupId,
            pendingOrigin,
            pendingAccount,
            acceptedDestination,
        ) {
            pendingOrigin = null
            pendingAccount = null
            acceptedDestination = null
            resultReady = false
        }
    }
    return ConversationTranscriptSaveAction(requests) {
        launchMarkdownTranscriptPicker(
            appState,
            owner,
            requests,
            pendingOrigin != null,
            resultReady,
            ConversationMarkdownTranscript.suggestedFileName(controller.group, latestTitle.value),
            onBegin = {
                acceptedDestination = null
                pendingOrigin = origin
                pendingAccount = accountRef
            },
            onLaunchFailure = {
                pendingOrigin = null
                pendingAccount = null
            },
            launch = launcher::launch,
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun rememberMarkdownTranscriptOwner(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    latestTitle: State<String>,
    accountRef: String?,
    runtimeGeneration: Int,
    groupId: String,
): TranscriptSaveOwner {
    val currentController = rememberUpdatedState(controller)
    val owner =
        remember(controller, accountRef, runtimeGeneration, groupId) {
            TranscriptSaveOwner(
                current = {
                    isMarkdownSaveOwnerCurrent(
                        appState = appState,
                        controller = controller,
                        currentController = currentController.value,
                        accountRef = accountRef,
                        runtimeGeneration = runtimeGeneration,
                        groupId = groupId,
                    )
                },
                export = { cacheDir ->
                    controller.exportConversationMarkdownTranscriptFile(
                        cacheDir = cacheDir,
                        conversationTitle = latestTitle.value,
                    )
                },
            )
        }
    DisposableEffect(owner) { onDispose { owner.invalidate() } }
    return owner
}

@Suppress("LongParameterList")
private fun isMarkdownSaveOwnerCurrent(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    currentController: ConversationController,
    accountRef: String?,
    runtimeGeneration: Int,
    groupId: String,
): Boolean =
    currentController === controller &&
        controller.group.groupIdHex == groupId &&
        accountRef != null &&
        controller.boundAccountRef == accountRef &&
        appState.activeAccountRef == accountRef &&
        appState.runtimeGeneration == runtimeGeneration &&
        !appState.appLock.screenVisible &&
        !appState.signOutInProgress &&
        !appState.wipeInProgress

@Suppress("LongParameterList", "MissingUseCall") // openOutputStream is closed inside saveConversationTranscript.
private suspend fun settleMarkdownTranscriptResult(
    context: Context,
    appState: WhiteNoiseAppState,
    requests: TranscriptSaveRequests,
    groupId: String,
    pendingOrigin: String?,
    pendingAccount: String?,
    acceptedDestination: String?,
    clearPending: () -> Unit,
) {
    val uri = acceptedDestination?.let(Uri::parse)
    val currentOrigin = "${appState.runtimeGeneration}:${appState.activeAccountRef}:$groupId"
    val request = requests.claimResult(uri != null && pendingAccount != null && pendingOrigin == currentOrigin)
    if (request == null || uri == null || pendingAccount == null) {
        clearPending()
        if (uri != null) {
            if (pendingAccount == appState.activeAccountRef) appState.present(R.string.document_save_interrupted)
            discardInterruptedCreatedDocument(context, uri)
        }
        return
    }
    try {
        saveConversationTranscript(
            cacheDir = context.cacheDir,
            accountRef = pendingAccount,
            owner = request.owner,
            openOutput = { context.contentResolver.openOutputStream(uri, "wt") },
            discardOutput = { discardTranscriptDocument(context.contentResolver, uri) },
        )
        clearPending()
        if (request.owner.isCurrent()) appState.presentTransient(R.string.markdown_transcript_saved)
    } catch (error: CancellationException) {
        throw error
    } catch (error: IOException) {
        clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } catch (error: SecurityException) {
        clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } catch (error: IllegalStateException) {
        clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } finally {
        requests.finish(request)
    }
}

private fun reportMarkdownSaveFailure(
    appState: WhiteNoiseAppState,
    owner: TranscriptSaveOwner,
    error: Throwable,
) {
    if (owner.isCurrent()) {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "CONVERSATION_MARKDOWN_SAVE", error)
    }
}

@Suppress("LongParameterList")
private fun launchMarkdownTranscriptPicker(
    appState: WhiteNoiseAppState,
    owner: TranscriptSaveOwner,
    requests: TranscriptSaveRequests,
    hasPendingOrigin: Boolean,
    resultReady: Boolean,
    suggestedName: String,
    onBegin: () -> Unit,
    onLaunchFailure: () -> Unit,
    launch: (String) -> Unit,
) {
    val staleOrigin = hasPendingOrigin && !requests.busy && !resultReady
    val request = if (!hasPendingOrigin || staleOrigin) requests.begin(owner) else null
    if (request == null) return
    try {
        onBegin()
        launch(suggestedName)
    } catch (error: ActivityNotFoundException) {
        onLaunchFailure()
        requests.finish(request)
        reportMarkdownPickerFailure(appState, owner, error)
    } catch (error: SecurityException) {
        onLaunchFailure()
        requests.finish(request)
        reportMarkdownPickerFailure(appState, owner, error)
    } catch (error: IllegalStateException) {
        onLaunchFailure()
        requests.finish(request)
        reportMarkdownPickerFailure(appState, owner, error)
    }
}

private fun reportMarkdownPickerFailure(
    appState: WhiteNoiseAppState,
    owner: TranscriptSaveOwner,
    error: Throwable,
) {
    if (owner.isCurrent()) {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "MARKDOWN_TRANSCRIPT_PICKER", error)
    }
}
