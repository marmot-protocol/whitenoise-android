@file:Suppress("FunctionNaming", "MatchingDeclarationName") // Compose functions and topic-named file.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.TrustedFetchPolicySnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.clearTrustedFetchSenders
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.normalizeTrustedSenderHex
import dev.ipf.whitenoise.android.state.profileDisplayName
import dev.ipf.whitenoise.android.state.resolveNostrEntityAccountIdHex
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.setTrustedFetchSender
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Derived account-scoped snapshot and filtered rows for [TrustedPeopleScreen]. */
internal data class TrustedPeopleUiData(
    val snapshot: TrustedFetchPolicySnapshot,
    val trustedEntries: List<TrustedPersonEntry>,
    val suggestionEntries: List<TrustedPersonEntry>,
)

/** Collects the account's trusted-fetch snapshot, trusted rows, and opt-in DM/follow suggestions. */
@Composable
internal fun rememberTrustedPeopleUiData(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    selfHex: String?,
    runtimeGeneration: Int,
    query: String,
): TrustedPeopleUiData {
    val rawSnapshot = appState.runtimeMirrors.trustedFetch.snapshot
    val blocks = appState.runtimeMirrors.blocks
    val blockSnapshot = Triple(blocks.accountRef, blocks.revision, blocks.available)
    val snapshot =
        if (accountRef != null && rawSnapshot.accountRef == accountRef) {
            rawSnapshot
        } else {
            TrustedFetchPolicySnapshot(accountRef = accountRef, status = TrustedFetchLoadStatus.Loading)
        }
    val loadedFollows =
        produceState(Triple<String?, Int, List<String>>(null, -1, emptyList()), accountRef, runtimeGeneration) {
            value = Triple(null, -1, emptyList())
            val loaded =
                if (accountRef == null || appState.marmotOrNull() == null) {
                    emptyList()
                } else {
                    runCatchingCancellable {
                        appState.marmotIo { accountFollows(accountRef) }
                    }.getOrDefault(emptyList())
                }
            value = Triple(accountRef, runtimeGeneration, loaded)
        }.value
    val followIds =
        loadedFollows.third
            .takeIf { loadedFollows.first == accountRef && loadedFollows.second == runtimeGeneration }
            .orEmpty()
    val forwardTargets = appState.forwardTargets()
    val allTrustedEntries =
        remember(snapshot.trustedSenders, appState.profileRevision) {
            snapshot.trustedSenders.sorted().map { appState.toTrustedPersonEntry(it) }
        }
    val allSuggestionEntries =
        remember(snapshot.trustedSenders, followIds, forwardTargets, blockSnapshot, selfHex, appState.profileRevision) {
            trustedSuggestionHexes(appState, followIds, selfHex, snapshot.trustedSenders)
                .map { appState.toTrustedPersonEntry(it) }
        }
    val trustedEntries =
        remember(allTrustedEntries, query) {
            if (query.isBlank()) allTrustedEntries else allTrustedEntries.filter { it.matches(query) }
        }
    val suggestionEntries =
        remember(allSuggestionEntries, query) {
            if (query.isBlank()) allSuggestionEntries else allSuggestionEntries.filter { it.matches(query) }
        }
    return TrustedPeopleUiData(snapshot, trustedEntries, suggestionEntries)
}

/** Resolves a user-entered npub or 64-character hex public key to canonical lowercase hex, or null. */
internal inline fun resolveTrustedSenderInput(
    raw: String,
    resolveBech32: (String) -> String?,
): String? {
    val trimmed = raw.trim()
    val stripped =
        if (trimmed.startsWith("nostr:", ignoreCase = true)) trimmed.drop("nostr:".length).trim() else trimmed
    return stripped.takeIf { it.isNotEmpty() }?.let { candidate ->
        normalizeTrustedSenderHex(candidate)
            ?: candidate
                .takeIf { it.startsWith("npub1", ignoreCase = true) || it.startsWith("nprofile1", ignoreCase = true) }
                ?.let(resolveBech32)
                ?.let(::normalizeTrustedSenderHex)
    }
}

/** Persists one trusted-sender toggle in MDK and surfaces a snackbar on failure for the active account/runtime. */
internal fun applyTrustedSenderMutation(
    appState: WhiteNoiseAppState,
    accountRef: String,
    senderHex: String,
    trusted: Boolean,
) {
    val launchGeneration = appState.runtimeGeneration
    appState.mutationsScope.launch {
        val saved = appState.setTrustedFetchSender(accountRef, senderHex, trusted)
        if (
            !saved &&
            appState.activeAccountRef == accountRef &&
            appState.runtimeGeneration == launchGeneration
        ) {
            appState.present(R.string.trusted_people_save_failed)
        }
    }
}

/** Projects [pubkeyHex] using only local cached profile metadata so rendering never initiates relay lookups. */
internal fun WhiteNoiseAppState.toTrustedPersonEntry(pubkeyHex: String): TrustedPersonEntry {
    val normalized = normalizeTrustedSenderHex(pubkeyHex) ?: pubkeyHex
    val fullNpub = npub(normalized)
    val short = shortNpub(normalized).ifBlank { normalized.take(12) }
    val name = profiles.profileDisplayName(normalized)?.takeIf { it.isNotBlank() } ?: short
    return TrustedPersonEntry(pubkeyHex = normalized, displayName = name, shortNpub = short, fullNpub = fullNpub)
}

/** Hosts the add-by-key, confirm-trust, and confirm-clear-all dialogs for [TrustedPeopleScreen] (#3375). */
@Composable
@Suppress("LongParameterList")
internal fun TrustedPeopleDialogs(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    accountLabel: String,
    selfHex: String?,
    alreadyTrusted: Set<String>,
    showAddKeyDialog: Boolean,
    confirmAddHex: String?,
    confirmClearAll: Boolean,
    onDismissAddKey: () -> Unit,
    onResolvedAddKey: (String) -> Unit,
    onDismissConfirmAdd: () -> Unit,
    onDismissClearAll: () -> Unit,
) {
    if (showAddKeyDialog) {
        AddTrustedKeyDialog(
            appState = appState,
            selfHex = selfHex,
            alreadyTrusted = alreadyTrusted,
            onDismiss = onDismissAddKey,
            onResolved = onResolvedAddKey,
        )
    }
    confirmAddHex?.let { candidateHex ->
        ConfirmTrustedCandidateHost(
            appState = appState,
            accountRef = accountRef,
            accountLabel = accountLabel,
            selfHex = selfHex,
            alreadyTrusted = alreadyTrusted,
            candidateHex = candidateHex,
            onDismiss = onDismissConfirmAdd,
        )
    }
    if (confirmClearAll && accountRef != null) {
        ConfirmClearAllTrustedDialog(
            accountLabel = accountLabel,
            onDismiss = onDismissClearAll,
            onConfirm = {
                onDismissClearAll()
                launchClearAllTrustedSenders(appState, accountRef)
            },
        )
    }
}

private fun isTrustedCandidateEligible(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    selfHex: String?,
    alreadyTrusted: Set<String>,
    candidateHex: String,
): Boolean {
    val blocked = accountRef != null && appState.runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, candidateHex)
    return candidateHex != selfHex && candidateHex !in alreadyTrusted && !blocked
}

@Composable
@Suppress("LongParameterList")
private fun ConfirmTrustedCandidateHost(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    accountLabel: String,
    selfHex: String?,
    alreadyTrusted: Set<String>,
    candidateHex: String,
    onDismiss: () -> Unit,
) {
    if (!isTrustedCandidateEligible(appState, accountRef, selfHex, alreadyTrusted, candidateHex)) {
        LaunchedEffect(candidateHex) { onDismiss() }
        return
    }
    ConfirmTrustPersonDialog(
        entry = appState.toTrustedPersonEntry(candidateHex),
        accountLabel = accountLabel,
        onDismiss = onDismiss,
        onConfirm = {
            onDismiss()
            val canPersist =
                accountRef != null &&
                    isTrustedCandidateEligible(appState, accountRef, selfHex, alreadyTrusted, candidateHex)
            if (canPersist) applyTrustedSenderMutation(appState, accountRef, candidateHex, trusted = true)
        },
    )
}

private fun launchClearAllTrustedSenders(
    appState: WhiteNoiseAppState,
    accountRef: String,
) {
    val launchGeneration = appState.runtimeGeneration
    appState.mutationsScope.launch {
        val saved = appState.clearTrustedFetchSenders(accountRef)
        val stillActive = appState.activeAccountRef == accountRef && appState.runtimeGeneration == launchGeneration
        if (!saved && stillActive) appState.present(R.string.trusted_people_save_failed)
    }
}

/** Dialog for entering a trusted sender key, validating off-main behind a latest-intent token. */
@Composable
private fun AddTrustedKeyDialog(
    appState: WhiteNoiseAppState,
    selfHex: String?,
    alreadyTrusted: Set<String>,
    onDismiss: () -> Unit,
    onResolved: (String) -> Unit,
) {
    val inputState = rememberTextFieldState()
    var errorRes by rememberSaveable { mutableStateOf<Int?>(null) }
    var requestToken by remember { mutableLongStateOf(0L) }
    val resolveScope = rememberCoroutineScope()
    LaunchedEffect(inputState.text) {
        errorRes = null
        requestToken++
    }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.trusted_people_add_title)) },
        text = {
            WhiteNoiseTextField(
                state = inputState,
                label = { Text(stringResource(R.string.trusted_people_add_key_label)) },
                supportingText = errorRes?.let { res -> { Text(stringResource(res)) } },
                errorMessage = errorRes?.let { stringResource(it) },
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.fillMaxWidth().testTag("trusted_people.add_key_input"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val candidate = inputState.text.toString()
                    val token = ++requestToken
                    resolveScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        val resolved =
                            resolveTrustedSenderInput(candidate) { appState.resolveNostrEntityAccountIdHex(it) }
                        if (requestToken != token || inputState.text.toString() != candidate) return@launch
                        when {
                            resolved == null -> errorRes = R.string.trusted_people_add_invalid_key
                            resolved == selfHex -> errorRes = R.string.trusted_people_add_self_error
                            resolved in alreadyTrusted -> errorRes = R.string.trusted_people_add_already_trusted
                            else -> onResolved(resolved)
                        }
                    }
                },
                modifier = Modifier.testTag("trusted_people.add_key_confirm"),
            ) { Text(stringResource(R.string.next)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ConfirmTrustPersonDialog(
    entry: TrustedPersonEntry,
    accountLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.trusted_people_confirm_title)) },
        text = {
            Text(
                stringResource(
                    R.string.trusted_people_confirm_body,
                    entry.displayName,
                    entry.shortNpub,
                    accountLabel,
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("trusted_people.confirm_trust"),
            ) { Text(stringResource(R.string.trusted_people_confirm_action)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ConfirmClearAllTrustedDialog(
    accountLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.trusted_people_clear_all)) },
        text = { Text(stringResource(R.string.trusted_people_clear_all_confirm, accountLabel)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("trusted_people.clear_all_confirm"),
            ) { Text(stringResource(R.string.trusted_people_clear_all)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
