@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.nameSearchNeedle
import dev.ipf.whitenoise.android.core.withoutAccents
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.TrustedFetchPolicySnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.normalizeTrustedSenderHex
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.refreshTrustedFetchPolicy
import dev.ipf.whitenoise.android.state.syncTrustedFetchPolicy
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactSearchField
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val TRUSTED_PEOPLE_CONTENT_TAG = "trusted-people-content"
private const val TRUSTED_PEOPLE_DEFAULT_BODY_LARGE_SP = 16f
private const val TRUSTED_PEOPLE_STACK_ACTION_FONT_SCALE = 1.3f

private fun shouldStackTrustedPersonAction(
    bodyLargeSp: Float,
    densityFontScale: Float,
): Boolean =
    (bodyLargeSp / TRUSTED_PEOPLE_DEFAULT_BODY_LARGE_SP) * densityFontScale >=
        TRUSTED_PEOPLE_STACK_ACTION_FONT_SCALE

/** Identity entry rendered in [TrustedPeopleScreen], always pairing display name with stable public key. */
internal data class TrustedPersonEntry(
    val pubkeyHex: String,
    val displayName: String,
    val shortNpub: String,
    val fullNpub: String,
) {
    private val plainName by lazy { withoutAccents(displayName) }

    /** Matches [query] against display name, ignoring accents, or short npub, full npub, or hex public key. */
    fun matches(query: String): Boolean {
        val needle = query.trim()
        if (needle.isEmpty()) return true
        return plainName.contains(nameSearchNeedle(needle), ignoreCase = true) ||
            shortNpub.contains(needle, ignoreCase = true) ||
            fullNpub.contains(needle, ignoreCase = true) ||
            pubkeyHex.contains(needle, ignoreCase = true)
    }
}

/**
 * Manages the active account's private MDK allowlist of trusted senders for automatic attachment downloads (#3375).
 * Distinguishes loading and read errors from an empty list, requires explicit confirmation before adding a key or
 * suggestion, and preserves unambiguous pubkey identity when multiple people share a display name.
 */
@Composable
internal fun TrustedPeopleScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val accountRef = appState.activeAccountRef
    val selfHex = appState.activeAccount?.accountIdHex?.let(::normalizeTrustedSenderHex)
    val runtimeGeneration = appState.runtimeGeneration
    LaunchedEffect(accountRef, runtimeGeneration) { appState.syncTrustedFetchPolicy(accountRef) }
    val accountLabel = activeAccountDisplayLabel(appState)
    var query by rememberSaveable(accountRef) { mutableStateOf("") }
    var showAddKeyDialog by rememberSaveable(accountRef) { mutableStateOf(false) }
    var confirmAddHex by rememberSaveable(accountRef) { mutableStateOf<String?>(null) }
    var confirmClearAll by rememberSaveable(accountRef) { mutableStateOf(false) }
    val uiData = rememberTrustedPeopleUiData(appState, accountRef, selfHex, runtimeGeneration, query)
    SettingsScaffold(title = stringResource(R.string.trusted_people_title), onBack = onBack) {
        SettingsList(
            modifier = Modifier.testTag(TRUSTED_PEOPLE_CONTENT_TAG),
            verticalArrangement = Arrangement.Top,
        ) {
            trustedPeopleListItems(
                appState = appState,
                accountRef = accountRef,
                accountLabel = accountLabel,
                snapshot = uiData.snapshot,
                query = query,
                onQueryChange = { query = it },
                trustedEntries = uiData.trustedEntries,
                suggestionEntries = uiData.suggestionEntries,
                onRetrySuggestions = uiData.retrySuggestions,
                onOpenAddDialog = { showAddKeyDialog = true },
                onRequestAddSuggestion = { confirmAddHex = it },
                onRequestClearAll = { confirmClearAll = true },
            )
        }
    }
    TrustedPeopleDialogs(
        appState,
        accountRef,
        accountLabel,
        selfHex,
        uiData.snapshot.trustedSenders,
        showAddKeyDialog,
        confirmAddHex,
        confirmClearAll,
        onDismissAddKey = { showAddKeyDialog = false },
        onResolvedAddKey = { hex ->
            showAddKeyDialog = false
            confirmAddHex = hex
        },
        onDismissConfirmAdd = { confirmAddHex = null },
        onDismissClearAll = { confirmClearAll = false },
    )
}

/** Emits the account scope note, restricted notice, and loading/error/ready body items. */
@Suppress("LongParameterList")
private fun LazyListScope.trustedPeopleListItems(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    accountLabel: String,
    snapshot: TrustedFetchPolicySnapshot,
    query: String,
    onQueryChange: (String) -> Unit,
    trustedEntries: List<TrustedPersonEntry>,
    suggestionEntries: List<TrustedPersonEntry>,
    onRetrySuggestions: (() -> Unit)?,
    onOpenAddDialog: () -> Unit,
    onRequestAddSuggestion: (String) -> Unit,
    onRequestClearAll: () -> Unit,
) {
    item(key = "scope") {
        SettingsExplainer(stringResource(R.string.trusted_people_account_scope, accountLabel))
    }
    if (snapshot.isRestricted && snapshot.trustedSenders.isEmpty()) {
        item(key = "restricted_empty_notice") {
            WhiteNoiseCallout(
                text = stringResource(R.string.trusted_people_restricted_empty_notice),
                modifier =
                    Modifier
                        .padding(top = WhiteNoiseSpacing.Related)
                        .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                        .testTag("trusted_people.restricted_empty_notice"),
            )
        }
    }
    when (snapshot.status) {
        TrustedFetchLoadStatus.Loading ->
            item(key = "loading") {
                Box(Modifier.padding(top = WhiteNoiseSpacing.Related)) { TrustedPeopleLoadingRow() }
            }
        TrustedFetchLoadStatus.Failed ->
            item(key = "error") {
                Box(Modifier.padding(top = WhiteNoiseSpacing.Related)) {
                    TrustedPeopleErrorCard(onRetry = { appState.refreshTrustedFetchPolicy(accountRef) })
                }
            }
        TrustedFetchLoadStatus.Ready ->
            trustedPeopleReadyItems(
                appState,
                accountRef,
                snapshot,
                query,
                onQueryChange,
                trustedEntries,
                suggestionEntries,
                onRetrySuggestions,
                onOpenAddDialog,
                onRequestAddSuggestion,
                onRequestClearAll,
            )
    }
}

/** Emits the search box, Add button, allowlist rows, and footer sections when trusted state is ready. */
@Suppress("LongParameterList")
private fun LazyListScope.trustedPeopleReadyItems(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    snapshot: TrustedFetchPolicySnapshot,
    query: String,
    onQueryChange: (String) -> Unit,
    trustedEntries: List<TrustedPersonEntry>,
    suggestionEntries: List<TrustedPersonEntry>,
    onRetrySuggestions: (() -> Unit)?,
    onOpenAddDialog: () -> Unit,
    onRequestAddSuggestion: (String) -> Unit,
    onRequestClearAll: () -> Unit,
) {
    item(key = "search") {
        WhiteNoiseCompactSearchField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = stringResource(R.string.trusted_people_search_placeholder),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = WhiteNoiseSpacing.Related)
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .testTag("trusted_people.search"),
        )
    }
    item(key = "add_action") {
        SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.Related)) {
            row("add_person") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.trusted_people_add_action),
                    onClick = onOpenAddDialog,
                    enabled = accountRef != null && !snapshot.clearingAll,
                    modifier = Modifier.testTag("trusted_people.add"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_person_add) },
                )
            }
        }
    }
    item(key = "trusted_section") {
        Box(Modifier.padding(top = WhiteNoiseSpacing.Related)) {
            SettingsSection(stringResource(R.string.trusted_people_list_section))
        }
    }
    trustedPeopleListSectionItems(
        appState = appState,
        entries = trustedEntries,
        hasAnyTrusted = snapshot.trustedSenders.isNotEmpty(),
        snapshot = snapshot,
        onRemove = { hex ->
            if (accountRef != null) applyTrustedSenderMutation(appState, accountRef, hex, trusted = false)
        },
    )
    trustedPeopleFooterItems(
        appState,
        accountRef,
        snapshot,
        suggestionEntries,
        onRetrySuggestions,
        onRequestAddSuggestion,
        onRequestClearAll,
    )
}

/** Emits the Clear All action and opt-in DM/follow suggestions section at the bottom of the list. */
@Suppress("LongParameterList")
private fun LazyListScope.trustedPeopleFooterItems(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    snapshot: TrustedFetchPolicySnapshot,
    suggestionEntries: List<TrustedPersonEntry>,
    onRetrySuggestions: (() -> Unit)?,
    onRequestAddSuggestion: (String) -> Unit,
    onRequestClearAll: () -> Unit,
) {
    if (snapshot.trustedSenders.isNotEmpty()) {
        item(key = "clear_all") {
            SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.Related)) {
                row("clear_all") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(R.string.trusted_people_clear_all),
                        onClick = onRequestClearAll,
                        enabled = accountRef != null && !snapshot.clearingAll,
                        destructive = true,
                        modifier = Modifier.testTag("trusted_people.clear_all"),
                        leading = { SettingsLeadingIcon(R.drawable.ic_delete) },
                    )
                }
            }
        }
    }
    if (suggestionEntries.isNotEmpty() || onRetrySuggestions != null) {
        item(key = "suggestions_section") {
            Box(Modifier.padding(top = WhiteNoiseSpacing.Related)) {
                SettingsSection(stringResource(R.string.trusted_people_suggestions_section))
            }
        }
        item(key = "suggestions_help") {
            SettingsExplainer(
                stringResource(R.string.trusted_people_suggestions_help),
                modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
            )
        }
        if (onRetrySuggestions != null) {
            item(key = "suggestions_error") { TrustedSuggestionsErrorCard(onRetrySuggestions) }
        }
        trustedSuggestionsItems(
            appState = appState,
            entries = suggestionEntries,
            snapshot = snapshot,
            onRequestAdd = onRequestAddSuggestion,
        )
    }
}

/** Collects non-self, non-trusted DM peer and follow pubkeys as opt-in suggestions (never auto-trusted). */
internal fun trustedSuggestionHexes(
    appState: WhiteNoiseAppState,
    followIds: List<String>,
    chats: List<ChatListItem>,
    selfHex: String?,
    alreadyTrusted: Set<String>,
): List<String> {
    val blocked = appState.runtimeMirrors.blocks
    val accountRef = appState.activeAccountRef
    val dmPeers =
        chats
            .asSequence()
            .filter { it.isDm() && !it.group.pendingConfirmation && !it.removed && !it.inviteConfirmationUnresolved }
            .mapNotNull { normalizeTrustedSenderHex(it.otherMemberAccount) }
    val follows = followIds.asSequence().mapNotNull(::normalizeTrustedSenderHex)
    return (dmPeers + follows)
        .distinct()
        .filter { hex ->
            hex != selfHex &&
                hex !in alreadyTrusted &&
                !blocked.isBlockedOrUnresolved(accountRef, hex)
        }.toList()
}

/** Inline progress indicator shown while the account's trusted-people state is loading. */
@Composable
private fun TrustedPeopleLoadingRow() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        modifier = Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.FormField).testTag("trusted_people.loading"),
    ) {
        LoadingIndicator(Modifier.size(SettingsRowDefaults.BusyIndicatorSize))
        Text(
            text = stringResource(R.string.trusted_people_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Error callout with Retry when MDK fails to read the account's trusted-people state. */
@Composable
private fun TrustedPeopleErrorCard(onRetry: () -> Unit) {
    WhiteNoiseCallout(
        text = stringResource(R.string.trusted_people_load_failed),
        isError = true,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("trusted_people.error"),
        trailing = {
            TextButton(onClick = onRetry, modifier = Modifier.testTag("trusted_people.retry")) {
                Text(stringResource(R.string.retry))
            }
        },
    )
}

/** Lazily emits the trusted-people allowlist or distinct empty / search-no-results states. */
private fun LazyListScope.trustedPeopleListSectionItems(
    appState: WhiteNoiseAppState,
    entries: List<TrustedPersonEntry>,
    hasAnyTrusted: Boolean,
    snapshot: TrustedFetchPolicySnapshot,
    onRemove: (String) -> Unit,
) {
    if (entries.isEmpty()) {
        item(key = "trusted_list_empty") {
            val title = stringResource(if (hasAnyTrusted) R.string.no_results else R.string.trusted_people_empty)
            val detail =
                stringResource(
                    if (hasAnyTrusted) R.string.chat_rows_no_results_detail else R.string.trusted_people_empty_detail,
                )
            val tag = if (hasAnyTrusted) "trusted_people.no_results" else "trusted_people.empty"
            WhiteNoiseEmptyState(title, detail, Modifier.padding(top = WhiteNoiseSpacing.Related).testTag(tag))
        }
        return
    }
    itemsIndexed(entries, key = { _, entry -> "trusted.${entry.pubkeyHex}" }) { index, entry ->
        val removeLabel = stringResource(R.string.trusted_people_remove_action)
        val stackAction =
            shouldStackTrustedPersonAction(
                MaterialTheme.typography.bodyLarge.fontSize.value,
                LocalDensity.current.fontScale,
            )
        val removeCd = stringResource(R.string.trusted_people_remove_cd, entry.displayName, entry.shortNpub)
        val actionButton: @Composable () -> Unit = {
            TextButton(
                onClick = { onRemove(entry.pubkeyHex) },
                enabled = !snapshot.isSenderBusy(entry.pubkeyHex),
                contentPadding =
                    if (stackAction) PaddingValues(vertical = 4.dp) else ButtonDefaults.TextButtonContentPadding,
                modifier =
                    Modifier
                        .testTag("trusted_people.remove.${entry.pubkeyHex}")
                        .semantics { contentDescription = removeCd },
            ) { Text(removeLabel) }
        }
        val first = index == 0
        Box(if (first) Modifier.padding(top = WhiteNoiseSpacing.Related).testTag("trusted_people.list") else Modifier) {
            PersonRow(
                title = entry.displayName,
                subtitle = entry.shortNpub,
                publicKey = entry.fullNpub,
                wrapPublicKey = true,
                avatarSeed = entry.pubkeyHex,
                avatarUrl = appState.privateContactAvatarSource(entry.pubkeyHex),
                avatarDomain = AvatarImageLoader.publicProfiles(),
                officialAccount = entry.pubkeyHex,
                allowRemoteAvatarFetch = false,
                index = index,
                count = entries.size,
                modifier = Modifier.testTag("trusted_people.row.${entry.pubkeyHex}"),
                secondaryContent = actionButton.takeIf { stackAction },
                trailing = actionButton.takeUnless { stackAction },
            )
        }
    }
}

/** Lazily emits opt-in DM and follow suggestions; tapping one opens an explicit confirmation dialog. */
private fun LazyListScope.trustedSuggestionsItems(
    appState: WhiteNoiseAppState,
    entries: List<TrustedPersonEntry>,
    snapshot: TrustedFetchPolicySnapshot,
    onRequestAdd: (String) -> Unit,
) {
    itemsIndexed(entries, key = { _, entry -> "suggestion.${entry.pubkeyHex}" }) { index, entry ->
        val addLabel = stringResource(R.string.trusted_people_confirm_action)
        val stackAction =
            shouldStackTrustedPersonAction(
                MaterialTheme.typography.bodyLarge.fontSize.value,
                LocalDensity.current.fontScale,
            )
        val buttonPadding =
            if (stackAction) {
                PaddingValues(horizontal = 0.dp, vertical = 4.dp)
            } else {
                ButtonDefaults.TextButtonContentPadding
            }
        val addCd = stringResource(R.string.trusted_people_add_cd, entry.displayName, entry.shortNpub)
        val actionButton: @Composable () -> Unit = {
            TextButton(
                onClick = { onRequestAdd(entry.pubkeyHex) },
                enabled = !snapshot.isSenderBusy(entry.pubkeyHex),
                contentPadding = buttonPadding,
                modifier =
                    Modifier
                        .testTag("trusted_people.add_suggestion.${entry.pubkeyHex}")
                        .semantics { contentDescription = addCd },
            ) { Text(addLabel) }
        }
        Box(
            modifier =
                Modifier
                    .padding(top = if (index == 0) WhiteNoiseSpacing.Related else 0.dp)
                    .then(if (index == 0) Modifier.testTag("trusted_people.suggestions") else Modifier),
        ) {
            PersonRow(
                title = entry.displayName,
                subtitle = entry.shortNpub,
                publicKey = entry.fullNpub,
                wrapPublicKey = true,
                avatarSeed = entry.pubkeyHex,
                avatarUrl = appState.privateContactAvatarSource(entry.pubkeyHex),
                avatarDomain = AvatarImageLoader.publicProfiles(),
                officialAccount = entry.pubkeyHex,
                allowRemoteAvatarFetch = false,
                index = index,
                count = entries.size,
                modifier = Modifier.testTag("trusted_people.suggestion.${entry.pubkeyHex}"),
                secondaryContent = actionButton.takeIf { stackAction },
                trailing = actionButton.takeUnless { stackAction },
            )
        }
    }
}
