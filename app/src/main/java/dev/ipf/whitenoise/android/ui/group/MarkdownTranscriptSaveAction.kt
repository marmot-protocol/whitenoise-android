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
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ConversationMarkdownTranscript
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarkdownTranscriptRangeChangedException
import dev.ipf.whitenoise.android.state.MarkdownTranscriptScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.exportConversationMarkdownTranscriptFile
import dev.ipf.whitenoise.android.state.markdownExportTitle
import dev.ipf.whitenoise.android.state.prepareMarkdownTranscriptScope
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.conversation.media.discardInterruptedCreatedDocument
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal const val CHAT_INFO_SAVE_MARKDOWN_TRANSCRIPT_TAG = "chat_info.save_markdown_transcript"

internal class MarkdownTranscriptSaveTrigger(
    private val requests: TranscriptSaveRequests,
    val save: (MarkdownTranscriptScope) -> Unit,
) {
    val busy: Boolean get() = requests.busy
}

private class PendingMarkdownSaveState(
    origin: String? = null,
    account: String? = null,
    confirmedScope: MarkdownTranscriptScope? = null,
    resultReady: Boolean = false,
    acceptedDestination: String? = null,
) {
    var origin by mutableStateOf(origin)
    var account by mutableStateOf(account)
    var confirmedScope by mutableStateOf(confirmedScope)
    var resultReady by mutableStateOf(resultReady)
    var acceptedDestination by mutableStateOf(acceptedDestination)

    fun begin(
        origin: String,
        account: String?,
        confirmedScope: MarkdownTranscriptScope,
    ) {
        acceptedDestination = null
        this.origin = origin
        this.account = account
        this.confirmedScope = confirmedScope
    }

    fun clearPending() {
        origin = null
        account = null
        confirmedScope = null
        acceptedDestination = null
        resultReady = false
    }

    fun clearLaunch() {
        origin = null
        account = null
        confirmedScope = null
    }
}

private const val SAVED_ORIGIN_INDEX = 0
private const val SAVED_ACCOUNT_INDEX = 1
private const val SAVED_RESULT_READY_INDEX = 2
private const val SAVED_DESTINATION_INDEX = 3
private const val SAVED_OLDEST_DATE_INDEX = 4
private const val SAVED_NEWEST_DATE_INDEX = 5
private const val SAVED_OLDEST_EPOCH_INDEX = 6
private const val SAVED_NEWEST_EPOCH_INDEX = 7
private const val SAVED_HAS_SCOPE_INDEX = 8

private val PendingMarkdownSaveStateSaver =
    listSaver<PendingMarkdownSaveState, String?>(
        save = { state ->
            listOf(
                state.origin,
                state.account,
                state.resultReady.toString(),
                state.acceptedDestination,
                state.confirmedScope?.oldestDateLabel,
                state.confirmedScope?.newestDateLabel,
                state.confirmedScope?.oldestTimestampSeconds?.toString(),
                state.confirmedScope?.newestTimestampSeconds?.toString(),
                (state.confirmedScope != null).toString(),
            )
        },
        restore = { saved ->
            val hasScope = saved.getOrNull(SAVED_HAS_SCOPE_INDEX) == "true"
            val scope =
                if (hasScope) {
                    MarkdownTranscriptScope(
                        oldestDateLabel = saved.getOrNull(SAVED_OLDEST_DATE_INDEX),
                        newestDateLabel = saved.getOrNull(SAVED_NEWEST_DATE_INDEX),
                        oldestTimestampSeconds = saved.getOrNull(SAVED_OLDEST_EPOCH_INDEX)?.toULongOrNull(),
                        newestTimestampSeconds = saved.getOrNull(SAVED_NEWEST_EPOCH_INDEX)?.toULongOrNull(),
                    )
                } else {
                    null
                }
            PendingMarkdownSaveState(
                origin = saved.getOrNull(SAVED_ORIGIN_INDEX),
                account = saved.getOrNull(SAVED_ACCOUNT_INDEX),
                confirmedScope = scope,
                resultReady = saved.getOrNull(SAVED_RESULT_READY_INDEX) == "true",
                acceptedDestination = saved.getOrNull(SAVED_DESTINATION_INDEX),
            )
        },
    )

/**
 * User-facing Chat Details row that confirms full-history scope and unencrypted plaintext output before
 * opening Android's document picker to save a readable Markdown transcript (#5161).
 */
@Composable
internal fun MarkdownTranscriptAction(
    context: SettingsRowContext,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
) {
    val accountAvailable = appState.activeAccountRef != null
    val groupTitleCopy = rememberGroupTitleCopy()
    appState.profileRevisionForCompose
    val exportTitle = controller.markdownExportTitle(groupTitleCopy)
    val ownerKey = Triple(controller, appState.activeAccountRef, appState.runtimeGeneration)
    var preparingScope by remember(ownerKey) { mutableStateOf(false) }
    var confirmedScope by remember(ownerKey) { mutableStateOf<MarkdownTranscriptScope?>(null) }
    var confirmOpen by remember(ownerKey) { mutableStateOf(false) }
    val saveAction =
        rememberMarkdownTranscriptSave(
            appState = appState,
            controller = controller,
            exportTitle = exportTitle,
            onRangeChanged = { updatedScope ->
                confirmedScope = updatedScope
                confirmOpen = true
            },
        )
    LaunchedEffect(preparingScope, ownerKey) {
        if (!preparingScope) return@LaunchedEffect
        val loadedScope = controller.prepareMarkdownTranscriptScope()
        preparingScope = false
        if (loadedScope != null) {
            confirmedScope = loadedScope
            confirmOpen = true
        }
    }
    val busy = preparingScope || saveAction.busy
    MarkdownTranscriptActionRow(
        context = context,
        busy = busy,
        enabled = accountAvailable && !busy,
        onClick = { preparingScope = true },
    )
    val activeScope = confirmedScope
    if (confirmOpen && activeScope != null) {
        MarkdownTranscriptConfirmDialog(
            ownerKey = ownerKey,
            scope = activeScope,
            confirmEnabled = accountAvailable && !busy,
            onConfirm = {
                confirmOpen = false
                saveAction.save(activeScope)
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
    exportTitle: String,
    onRangeChanged: (MarkdownTranscriptScope) -> Unit,
): MarkdownTranscriptSaveTrigger {
    val context = LocalContext.current
    val requests = remember { TranscriptSaveRequests() }
    val latestTitle = rememberUpdatedState(exportTitle)
    val latestOnRangeChanged = rememberUpdatedState(onRangeChanged)
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    val groupId = controller.group.groupIdHex
    val origin = "$runtimeGeneration:$accountRef:$groupId"
    val pending = rememberSaveable(saver = PendingMarkdownSaveStateSaver) { PendingMarkdownSaveState() }
    val latestExpectedScope = rememberUpdatedState(pending.confirmedScope)
    val owner =
        rememberMarkdownTranscriptOwner(
            appState,
            controller,
            latestTitle,
            latestExpectedScope,
            accountRef,
            runtimeGeneration,
            groupId,
        )
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
            if (pending.origin != null && !pending.resultReady) {
                pending.acceptedDestination = uri?.toString()
                pending.resultReady = true
            }
        }
    LaunchedEffect(pending.resultReady, appState.appLock.screenVisible, origin) {
        if (!pending.resultReady || appState.appLock.screenVisible) return@LaunchedEffect
        settleMarkdownTranscriptResult(
            context,
            appState,
            requests,
            groupId,
            pending,
            onRangeChanged = { updatedScope -> latestOnRangeChanged.value(updatedScope) },
        )
    }
    return MarkdownTranscriptSaveTrigger(requests) { confirmedScope ->
        launchMarkdownTranscriptPicker(
            appState = appState,
            owner = owner,
            requests = requests,
            hasPendingOrigin = pending.origin != null,
            resultReady = pending.resultReady,
            suggestedName = ConversationMarkdownTranscript.suggestedFileName(controller.group, latestTitle.value),
            onBegin = { pending.begin(origin, accountRef, confirmedScope) },
            onLaunchFailure = pending::clearLaunch,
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
    latestExpectedScope: State<MarkdownTranscriptScope?>,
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
                        expectedScope = latestExpectedScope.value,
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
    pending: PendingMarkdownSaveState,
    onRangeChanged: (MarkdownTranscriptScope) -> Unit,
) {
    val pendingOrigin = pending.origin
    val pendingAccount = pending.account
    val uri = pending.acceptedDestination?.let(Uri::parse)
    val currentOrigin = "${appState.runtimeGeneration}:${appState.activeAccountRef}:$groupId"
    val request = requests.claimResult(uri != null && pendingAccount != null && pendingOrigin == currentOrigin)
    if (request == null || uri == null || pendingAccount == null) {
        discardUnclaimedMarkdownResult(context, appState, pending, pendingAccount, uri)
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
        pending.clearPending()
        if (request.owner.isCurrent()) appState.presentTransient(R.string.markdown_transcript_saved)
    } catch (changed: MarkdownTranscriptRangeChangedException) {
        pending.clearPending()
        if (request.owner.isCurrent()) onRangeChanged(changed.updatedScope)
    } catch (error: CancellationException) {
        throw error
    } catch (error: IOException) {
        pending.clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } catch (error: SecurityException) {
        pending.clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } catch (error: IllegalStateException) {
        pending.clearPending()
        reportMarkdownSaveFailure(appState, request.owner, error)
    } finally {
        requests.finish(request)
    }
}

private suspend fun discardUnclaimedMarkdownResult(
    context: Context,
    appState: WhiteNoiseAppState,
    pending: PendingMarkdownSaveState,
    pendingAccount: String?,
    uri: Uri?,
) {
    pending.clearPending()
    if (uri != null) {
        if (pendingAccount == appState.activeAccountRef) appState.present(R.string.document_save_interrupted)
        discardInterruptedCreatedDocument(context, uri)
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
