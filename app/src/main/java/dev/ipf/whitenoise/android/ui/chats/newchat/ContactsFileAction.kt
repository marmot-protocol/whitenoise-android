package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ContactsFileFormat
import dev.ipf.whitenoise.android.core.ContactsFileParseResult
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ContactsImportAccount
import dev.ipf.whitenoise.android.state.ContactsImportCandidate
import dev.ipf.whitenoise.android.state.ContactsImportRunOutcome
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.buildContactsExportPayload
import dev.ipf.whitenoise.android.state.contactsImportAccountSummary
import dev.ipf.whitenoise.android.state.contactsImportOperations
import dev.ipf.whitenoise.android.state.planContactsImport
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.state.runContactsImport
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.conversation.media.discardInterruptedCreatedDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val CONTACTS_FILE_MENU_BUTTON_TAG = "contacts_file.menu_button"

/** Top-bar overflow menu for importing or exporting Nostr contacts as CSV or JSON (#5162). */
@Composable
@Suppress("FunctionNaming")
internal fun ContactsFileTopBarAction(
    appState: WhiteNoiseAppState,
    enabled: Boolean = true,
) {
    val accountRef = appState.activeAccountRef ?: return
    val accountIdHex = appState.activeAccount?.accountIdHex ?: return
    val controller = rememberContactsFileController(appState, accountRef, accountIdHex)
    ContactsFileMenuButton(
        enabled = enabled && !controller.busy,
        onImport = controller::launchImportPicker,
        onExportCsv = { controller.launchExportPicker(ContactsFileFormat.Csv) },
        onExportJson = { controller.launchExportPicker(ContactsFileFormat.Json) },
    )
    controller.dialogState?.let { dialog ->
        ContactsImportReviewDialog(
            state = dialog,
            ownerKey = controller.owner,
            onConfirmImport = controller::confirmImport,
            onRetryMissing = controller::retryMissing,
            onCancelOrDismiss = controller::cancelOrDismiss,
        )
    }
}

/** Pure presentation menu button shared by contact surfaces and screenshot coverage. */
@Composable
@Suppress("FunctionNaming")
internal fun ContactsFileMenuButton(
    enabled: Boolean,
    onImport: () -> Unit,
    onExportCsv: () -> Unit,
    onExportJson: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.testTag(CONTACTS_FILE_MENU_BUTTON_TAG),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_vert),
                contentDescription = stringResource(R.string.contacts_file_actions),
            )
        }
        WhiteNoiseDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            items =
                listOf(
                    WhiteNoiseMenuItem(
                        stringResource(R.string.contacts_import_action),
                        {
                            expanded = false
                            onImport()
                        },
                        R.drawable.ic_upload_file,
                    ),
                    WhiteNoiseMenuItem(
                        stringResource(R.string.contacts_export_csv_action),
                        {
                            expanded = false
                            onExportCsv()
                        },
                        R.drawable.ic_download,
                    ),
                    WhiteNoiseMenuItem(
                        stringResource(R.string.contacts_export_json_action),
                        {
                            expanded = false
                            onExportJson()
                        },
                        R.drawable.ic_download,
                    ),
                ),
        )
    }
}

internal data class ContactsFileOwner(
    val accountRef: String,
    val accountIdHex: String,
    val runtimeGeneration: Int,
) {
    val originToken: String get() = "$runtimeGeneration:$accountRef:$accountIdHex"
}

/** Owns account-fenced SAF pickers, import planning, sequential follow execution, and exports. */
@Suppress("TooManyFunctions")
internal class ContactsFileController(
    private val context: Context,
    private val appState: WhiteNoiseAppState,
    private val scope: CoroutineScope,
    val owner: ContactsFileOwner,
    private val openImportDocument: () -> Unit,
    private val createExportDocument: (ContactsFileFormat) -> Unit,
) {
    var dialogState by mutableStateOf<ContactsImportDialogState?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    private var activeJob: Job? = null

    fun isCurrent(): Boolean =
        appState.activeAccountRef == owner.accountRef &&
            appState.runtimeGeneration == owner.runtimeGeneration &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress &&
            !appState.appLock.screenVisible

    fun invalidate() {
        activeJob?.cancel()
        activeJob = null
        dialogState = null
        busy = false
    }

    @Suppress("TooGenericExceptionCaught")
    fun launchImportPicker() {
        if (!isCurrent() || busy) return
        try {
            openImportDocument()
        } catch (error: Exception) {
            if (isCurrent()) {
                appState.presentFailure(R.string.contacts_import_error_title, "CONTACTS_IMPORT_PICKER", error)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun launchExportPicker(format: ContactsFileFormat) {
        if (!isCurrent() || busy) return
        try {
            createExportDocument(format)
        } catch (error: Exception) {
            if (isCurrent()) {
                appState.presentFailure(R.string.contacts_export_failed, "CONTACTS_EXPORT_PICKER", error)
            }
        }
    }

    fun onImportDocumentSelected(
        uri: Uri?,
        originMatched: Boolean,
    ) {
        if (!originMatched || uri == null || !isCurrent()) return
        activeJob?.cancel()
        dialogState = ContactsImportDialogState.Loading
        activeJob = scope.launch { loadAndPlanImport(uri) }
    }

    fun onExportDocumentSelected(
        format: ContactsFileFormat,
        uri: Uri?,
        originMatched: Boolean,
    ) {
        if (uri == null) return
        if (!originMatched || !isCurrent()) {
            scope.launch { discardInterruptedCreatedDocument(context, uri) }
            return
        }
        activeJob?.cancel()
        busy = true
        activeJob = scope.launch { writeExportDocument(format, uri) }
    }

    fun confirmImport() {
        val review = dialogState as? ContactsImportDialogState.Review ?: return
        if (!isCurrent() || review.plan.newFollows.isEmpty()) {
            if (!isCurrent()) invalidate()
            return
        }
        val label = contactsImportAccountSummary(review.plan.account.displayName, review.plan.account.shortNpub)
        startFollowBatch(label, review.plan.newFollows, alreadyCompleted = emptySet(), priorAdded = 0)
    }

    fun retryMissing() {
        val partial = dialogState as? ContactsImportDialogState.Partial ?: return
        if (!isCurrent() || partial.remainingCandidates.isEmpty()) {
            if (!isCurrent()) invalidate()
            return
        }
        startFollowBatch(
            accountLabel = partial.accountLabel,
            candidates = partial.remainingCandidates,
            alreadyCompleted = partial.completedHexes,
            priorAdded = partial.addedCount,
        )
    }

    fun cancelOrDismiss() {
        activeJob?.cancel()
        activeJob = null
        dialogState = null
        busy = false
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun loadAndPlanImport(uri: Uri) {
        val result = withContext(Dispatchers.IO) { readAndParseContactsUri(context, uri) }
        if (!isCurrent()) {
            invalidate()
            return
        }
        when (result) {
            ContactsUriReadResult.TooLarge ->
                dialogState = ContactsImportDialogState.Error(R.string.contacts_import_error_too_large)
            ContactsUriReadResult.Invalid ->
                dialogState = ContactsImportDialogState.Error(R.string.contacts_import_error_invalid_format)
            ContactsUriReadResult.Unreadable ->
                dialogState = ContactsImportDialogState.Error(R.string.contacts_import_error_unreadable)
            is ContactsUriReadResult.Parsed -> planParsedContacts(result.parsed)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun planParsedContacts(parsed: ContactsFileParseResult.Parsed) {
        try {
            val ops = appState.contactsImportOperations(owner.accountRef, owner.runtimeGeneration)
            val existing = ops.loadCurrentFollowHexes()
            val account =
                ContactsImportAccount(
                    accountRef = owner.accountRef,
                    accountIdHex = owner.accountIdHex,
                    displayName = appState.displayName(owner.accountIdHex),
                    shortNpub = appState.shortNpub(owner.accountIdHex),
                )
            val plan = planContactsImport(parsed.format, account, parsed.rows, existing, ops)
            if (isCurrent()) dialogState = ContactsImportDialogState.Review(plan) else invalidate()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (isCurrent()) dialogState = ContactsImportDialogState.Error(R.string.contacts_import_error_unreadable)
        }
    }

    private fun startFollowBatch(
        accountLabel: String,
        candidates: List<ContactsImportCandidate>,
        alreadyCompleted: Set<String>,
        priorAdded: Int,
    ) {
        activeJob?.cancel()
        busy = true
        dialogState = ContactsImportDialogState.Importing(accountLabel, 0, candidates.size)
        val ops = appState.contactsImportOperations(owner.accountRef, owner.runtimeGeneration)
        activeJob =
            scope.launch {
                try {
                    val outcome =
                        runContactsImport(
                            candidates = candidates,
                            operations = ops,
                            isCurrent = ::isCurrent,
                            alreadyCompletedHexes = alreadyCompleted,
                            onProgress = { progress ->
                                if (isCurrent()) {
                                    dialogState =
                                        ContactsImportDialogState.Importing(
                                            accountLabel = accountLabel,
                                            completedCount = progress.completedCount,
                                            totalCount = progress.totalCount,
                                        )
                                }
                            },
                        )
                    handleImportOutcome(accountLabel, priorAdded, outcome)
                } finally {
                    busy = false
                }
            }
    }

    private fun handleImportOutcome(
        accountLabel: String,
        priorAdded: Int,
        outcome: ContactsImportRunOutcome,
    ) {
        if (!isCurrent()) {
            invalidate()
            return
        }
        when (outcome) {
            is ContactsImportRunOutcome.Completed -> presentImportCompleted(priorAdded + outcome.addedCount)
            is ContactsImportRunOutcome.Partial -> {
                val detail =
                    outcome.lastError?.let { error ->
                        privacySafeErrorPresentation("CONTACTS_IMPORT", error).message.resolve(context)
                    }
                dialogState =
                    ContactsImportDialogState.Partial(
                        accountLabel = accountLabel,
                        addedCount = priorAdded + outcome.addedCount,
                        remainingCandidates = outcome.remainingCandidates,
                        completedHexes = outcome.completedHexes,
                        errorDetail = detail,
                    )
            }
            is ContactsImportRunOutcome.Aborted -> invalidate()
        }
    }

    private fun presentImportCompleted(totalAdded: Int) {
        dialogState = null
        if (totalAdded > 0) {
            val text =
                context.resources.getQuantityString(R.plurals.contacts_import_completed_toast, totalAdded, totalAdded)
            appState.presentTransient(AppText.Plain(text), kind = TransientNoticeKind.Confirmation)
        } else {
            appState.presentTransient(R.string.contacts_import_already_followed_toast)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun writeExportDocument(
        format: ContactsFileFormat,
        uri: Uri,
    ) {
        var written = false
        try {
            val ops = appState.contactsImportOperations(owner.accountRef, owner.runtimeGeneration)
            val follows = ops.loadCurrentFollowHexes().toList()
            if (isCurrent()) {
                val (payload, count) = buildContactsExportPayload(format, follows, owner.accountIdHex, ops.encodeNpub)
                if (isCurrent()) {
                    writeContactsUtf8Document(context, uri, payload)
                    written = true
                    if (isCurrent()) presentExportCompleted(count)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (isCurrent()) appState.presentFailure(R.string.contacts_export_failed, "CONTACTS_EXPORT", error)
        } finally {
            if (!written) withContext(NonCancellable) { discardInterruptedCreatedDocument(context, uri) }
            busy = false
        }
    }

    private fun presentExportCompleted(count: Int) {
        val message =
            if (count == 0) {
                context.getString(R.string.contacts_export_empty)
            } else {
                context.resources.getQuantityString(R.plurals.contacts_export_completed_toast, count, count)
            }
        appState.presentTransient(AppText.Plain(message), kind = TransientNoticeKind.Confirmation)
    }
}

@Composable
private fun rememberContactsFileController(
    appState: WhiteNoiseAppState,
    accountRef: String,
    accountIdHex: String,
): ContactsFileController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner =
        remember(accountRef, accountIdHex, appState.runtimeGeneration) {
            ContactsFileOwner(accountRef, accountIdHex, appState.runtimeGeneration)
        }
    val pendingOrigin = rememberSaveable { mutableStateOf<String?>(null) }
    val pendingExportFormat = rememberSaveable { mutableStateOf<String?>(null) }
    var controllerRef by remember { mutableStateOf<ContactsFileController?>(null) }
    val openImportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val matched = pendingOrigin.value == owner.originToken
            pendingOrigin.value = null
            controllerRef?.onImportDocumentSelected(uri, originMatched = matched)
        }
    val launchExport =
        rememberContactsExportLauncher(
            owner = owner,
            pendingOrigin = pendingOrigin,
            pendingExportFormat = pendingExportFormat,
            onResult = { format, uri, matched ->
                controllerRef?.onExportDocumentSelected(format, uri, originMatched = matched)
            },
        )
    val controller =
        remember(owner) {
            ContactsFileController(
                context = context,
                appState = appState,
                scope = scope,
                owner = owner,
                openImportDocument = {
                    pendingOrigin.value = owner.originToken
                    pendingExportFormat.value = null
                    runCatching { openImportLauncher.launch(arrayOf("*/*")) }.onFailure {
                        pendingOrigin.value = null
                        throw it
                    }
                },
                createExportDocument = launchExport,
            )
        }
    controllerRef = controller
    ContactsFileLifecycleFence(controller, appState)
    return controller
}

@Composable
private fun rememberContactsExportLauncher(
    owner: ContactsFileOwner,
    pendingOrigin: MutableState<String?>,
    pendingExportFormat: MutableState<String?>,
    onResult: (ContactsFileFormat, Uri?, Boolean) -> Unit,
): (ContactsFileFormat) -> Unit {
    val createCsv =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ContactsFileFormat.Csv.mimeType)) {
            val matched =
                pendingOrigin.value == owner.originToken && pendingExportFormat.value == ContactsFileFormat.Csv.name
            pendingOrigin.value = null
            pendingExportFormat.value = null
            onResult(ContactsFileFormat.Csv, it, matched)
        }
    val createJson =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ContactsFileFormat.Json.mimeType)) {
            val matched =
                pendingOrigin.value == owner.originToken && pendingExportFormat.value == ContactsFileFormat.Json.name
            pendingOrigin.value = null
            pendingExportFormat.value = null
            onResult(ContactsFileFormat.Json, it, matched)
        }
    return { format ->
        pendingOrigin.value = owner.originToken
        pendingExportFormat.value = format.name
        runCatching {
            when (format) {
                ContactsFileFormat.Csv -> createCsv.launch(format.defaultFileName)
                ContactsFileFormat.Json -> createJson.launch(format.defaultFileName)
            }
        }.onFailure {
            pendingOrigin.value = null
            pendingExportFormat.value = null
            throw it
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsFileLifecycleFence(
    controller: ContactsFileController,
    appState: WhiteNoiseAppState,
) {
    DisposableEffect(controller) { onDispose { controller.invalidate() } }
    LaunchedEffect(
        controller,
        appState.activeAccountRef,
        appState.runtimeGeneration,
        appState.signOutInProgress,
        appState.wipeInProgress,
        appState.appLock.screenVisible,
    ) {
        if (!controller.isCurrent()) controller.invalidate()
    }
}
