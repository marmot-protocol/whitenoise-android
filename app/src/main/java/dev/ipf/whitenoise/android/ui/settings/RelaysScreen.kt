package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canRemoveRelay
import dev.ipf.whitenoise.android.state.loadAccountRelayLists
import dev.ipf.whitenoise.android.state.refreshAccountRelayLists
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Relays: the account's published relay lists with their recovery actions, then every relay the account uses with
 * the lists it serves, an Add relay sheet, a detail page per relay and Restore default relays. MDK's relay health adds
 * a status per relay, warnings about the inbox list with the repair each offers, and an inbox check. Every edit goes
 * through MarmotKit's validated publish path; nothing here mutates group routes (D08).
 *
 * The list and one relay are separate Settings pages (#4095): the list opens a relay through [onOpenRelay], and the
 * relay page passes its URL as [selectedUrl]. A relay that is no longer in the account's lists, as after Remove,
 * returns to the list.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun RelaysScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onFeedback: (dev.ipf.whitenoise.android.state.ToastMessage) -> Unit = {},
    destination: SettingsDetail = SettingsDetail.Relays,
    selectedUrl: String? = null,
    onOpenRelay: (String) -> Unit = {},
    review: List<RelayListChange>? = null,
) {
    val account = appState.activeAccountRef
    val feedbackRuntime = appState.runtimeGeneration

    val session = appState.relayListSession()
    val lists = session.projected

    /** Shows publication feedback once the owning account is still active. */
    fun deliverFeedback(previous: dev.ipf.whitenoise.android.state.ToastMessage?) {
        val fresh = appState.toast?.takeIf { it !== previous }
        if (appState.ownsRelayLists(session) && fresh != null) onFeedback(fresh)
    }
    val operations = remember(appState, account) { appState.relayOperationState(account) }
    val busy = operations.busy
    var addingInboxOnly by rememberSaveable(account) { mutableStateOf<Boolean?>(null) }
    var restoreDialog by rememberSaveable(account) { mutableStateOf(false) }
    var removeInbox by remember(account) { mutableStateOf<List<String>?>(null) }
    val relayHealth = rememberAccountRelayHealth(appState, account, session.confirmed)
    // One scope per health holder, so a check is cancelled when the account or runtime changes.
    val healthScope = key(relayHealth) { rememberCoroutineScope() }

    /** Reads relay lists without publishing and keeps the previous projection on failure. */
    fun runRefresh(block: suspend () -> AccountRelayListsFfi?) {
        if (!appState.ownsRelayLists(session)) {
            session.refresh = RelayListRefresh.Failed
            return
        }
        operations.launch(
            launcher = appState::launchMutation,
            onStarted = { session.refresh = RelayListRefresh.Running },
        ) {
            val updated = block()
            if (updated != null) session.confirmed = updated
            session.refresh = if (updated == null) RelayListRefresh.Failed else RelayListRefresh.Idle
        }
    }

    /** Runs a relay list edit under the shared mutation launcher, once the lists it changes have loaded. */
    fun runEdit(block: suspend () -> AccountRelayListsFfi?) {
        if (session.confirmed == null || !appState.ownsRelayLists(session)) return
        operations.launch(launcher = appState::launchMutation) {
            val previousToast = appState.toast
            val result = block()
            deliverFeedback(previousToast)
            val updated = result ?: account?.let { appState.loadAccountRelayLists(it) }
            if (updated != null) session.confirmed = updated
        }
    }

    val editor = AccountRelayEditor(appState, account, operations)

    LaunchedEffect(session, operations) {
        // Reopening this account during a mutation must load its result after the existing operation finishes.
        snapshotFlow { operations.busy }.first { !it }
        runRefresh { account?.let { appState.loadAccountRelayLists(it) } }
    }

    val relays = lists?.let(::accountRelays).orEmpty()
    selectedUrl?.let { url ->
        val pendingRoles = session.pendingRoles(url)
        // Turning off every role keeps the page open until the relay is really gone or a switch comes back.
        val relay =
            relays.firstOrNull { it.url == url }
                ?: AccountRelay(url, emptySet()).takeIf { pendingRoles.isNotEmpty() }
        if (relay == null) {
            RelayDetailsLoadingOrRetry(
                listsLoaded = lists != null,
                failed = session.refresh == RelayListRefresh.Failed,
                busy = busy,
                onBack = onBack,
                onRetry = {
                    runRefresh {
                        account?.let { appState.loadAccountRelayLists(it) }
                    }
                },
            )
            return
        } else {
            RelayDetailsScreen(
                relay = relay,
                lists = lists,
                // Queued role changes accept more; any other operation still holds the page.
                busy = busy && !session.editing,
                onBack = onBack,
                health = relayHealth?.health?.rowFor(url),
                pendingRoles = pendingRoles,
                onSetRole = { role, enabled ->
                    editor.queue(listOf(RelayRoleEdit(role, url, enabled)), session, ::deliverFeedback)
                },
                onRemove = { if (editor.queue(relay.removal(), session, ::deliverFeedback)) onBack() },
            )
            return
        }
    }

    RelaysContent(
        state = RelaysUiState(lists = lists, refresh = session.refresh, busy = busy),
        destination = destination,
        review = review,
        onBack = onBack,
        onOpenRelay = onOpenRelay,
        onAdd = { addingInboxOnly = false },
        onRefresh = {
            runRefresh { account?.let { appState.refreshAccountRelayLists(it) } }
        },
        onRestore = { restoreDialog = true },
        health = relayHealth?.view(healthScope, { addingInboxOnly = true }, { removeInbox = it }),
    )
    removeInbox?.let { urls ->
        // A relay also in the profile list stays there; only its inbox entry goes.
        ConfirmDialog(
            title = stringResource(R.string.relay_health_remove_title),
            message = stringResource(R.string.relay_health_remove_detail, relayNames(urls, relayHealth?.health)),
            confirmLabel = stringResource(R.string.remove),
            destructive = true,
            onConfirm = {
                removeInbox = null
                runEdit {
                    var updated = session.confirmed
                    updated?.let { inboxEntriesFor(it, urls) }.orEmpty().forEach { entry ->
                        updated = editor.set(RelayListKind.Inbox, entry, present = false) ?: updated
                    }
                    updated
                }
            },
            onDismiss = { removeInbox = null },
        )
    }
    addingInboxOnly?.let { inboxOnly ->
        RelayAddition(
            appState = appState,
            editor = editor,
            relays = relays,
            busy = busy,
            ownerKey = account to feedbackRuntime,
            inboxOnly = inboxOnly,
            runEdit = ::runEdit,
            onDismiss = { addingInboxOnly = null },
        )
    }
    if (restoreDialog) {
        ConfirmDialog(
            title = stringResource(R.string.restore_default_relays_question),
            message = stringResource(R.string.relay_restore_detail),
            confirmLabel = stringResource(R.string.restore_defaults),
            onConfirm = {
                restoreDialog = false
                runEdit { editor.restoreDefaults() }
            },
            onDismiss = { restoreDialog = false },
            // Custom relays the person added are discarded and must be re-added by hand.
            destructive = true,
            confirmModifier =
                Modifier.explainOnLongPress(R.string.restore_defaults, R.string.explanation_relays_restore_confirm),
        )
    }
}

/** Owns the form state for manual relay entry and the optional Inbox repair. */
@Composable
private fun RelayAddition(
    appState: WhiteNoiseAppState,
    editor: AccountRelayEditor,
    relays: List<AccountRelay>,
    busy: Boolean,
    ownerKey: Any?,
    inboxOnly: Boolean,
    runEdit: (suspend () -> AccountRelayListsFfi?) -> Unit,
    onDismiss: () -> Unit,
) {
    var rejectedUrls by remember(ownerKey) { mutableStateOf(emptyList<String>()) }
    var suggestionError by remember(ownerKey) { mutableStateOf<String?>(null) }
    var confirmNewLists by remember(ownerKey) { mutableStateOf<(() -> Unit)?>(null) }

    /**
     * Sends one edit per missing role and leaves failures visible in this sheet instance. A list that no read found is
     * published only once the person confirms it, which submits again with it in [newLists] (#3818). The question
     * waits until this edit has ended, because a confirmation sent while it is still busy would be dropped.
     */
    fun submitRelayAddition(
        urls: List<String>,
        roles: Set<AccountRelayRole>,
        keepExistingInboxRelays: Boolean,
        finishExit: () -> Unit,
        newLists: Set<RelayListKind> = emptySet(),
    ) {
        runEdit {
            rejectedUrls = emptyList()
            suggestionError = null
            val previousToast = appState.toast
            val result = editor.addRoles(relays, urls, roles, keepExistingInboxRelays, newLists)
            when (result) {
                is RelayAdditionResult.Added -> finishExit()
                is RelayAdditionResult.NewListsNotFound ->
                    confirmNewLists = {
                        confirmNewLists = null
                        submitRelayAddition(urls, roles, keepExistingInboxRelays, finishExit, result.kinds)
                    }
                is RelayAdditionResult.Failed -> {
                    rejectedUrls = urls
                    val currentToast = appState.toast?.takeIf { keepExistingInboxRelays && it !== previousToast }
                    suggestionError = currentToast?.detail?.resolve(appState.appContext)
                }
            }
            result.lists
        }
    }

    AddRelaySheet(
        existing = relays,
        busy = busy,
        rejectedUrls = rejectedUrls,
        ownerKey = ownerKey,
        initialRoles = if (inboxOnly) setOf(AccountRelayRole.Inbox) else AccountRelayRole.entries.toSet(),
        suggestedInboxRelays = suggestedInboxRelays(relays),
        suggestionError = suggestionError,
        onDismiss = onDismiss,
        onAdd = { urls, roles, finishExit -> submitRelayAddition(urls, roles, false, finishExit) },
        onAddSuggested = { urls, finishExit ->
            submitRelayAddition(urls, setOf(AccountRelayRole.Inbox), true, finishExit)
        },
    )
    confirmNewLists?.takeIf { !busy }?.let {
        NewRelayListConfirmDialog(onConfirm = it, onDismiss = { confirmNewLists = null })
    }
}

/** Loading frame or Retry fallback while [RelaysScreen] waits for a direct relay detail route's lists. */
@Composable
private fun RelayDetailsLoadingOrRetry(
    listsLoaded: Boolean,
    failed: Boolean,
    busy: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
) {
    val currentOnBack by rememberUpdatedState(onBack)
    // Lists still loading show the page's frame; loaded lists without the relay return to the list.
    LaunchedEffect(listsLoaded, busy) { if (listsLoaded && !busy) currentOnBack() }
    SettingsScaffold(title = stringResource(R.string.relay), onBack = onBack) {
        if (!listsLoaded && failed && !busy) {
            // A failed first load would otherwise spin forever, so the page offers the list's Retry.
            TextButton(
                onClick = onRetry,
                modifier = Modifier.padding(WhiteNoiseSpacing.Section).testTag("relay.details.retry"),
            ) { Text(stringResource(R.string.retry)) }
        } else {
            CircularProgressIndicator(
                Modifier.padding(WhiteNoiseSpacing.Section).testTag("relay.details.loading"),
            )
        }
    }
}

/**
 * The list screen without any state ownership, so tests can render every projection. With [health], invitation delivery
 * leads the screen: MDK's inbox warnings, their repairs and Check inbox relays. Each relay row then carries its status.
 */
@Suppress("LongMethod")
@Composable
internal fun RelaysContent(
    state: RelaysUiState,
    onBack: () -> Unit,
    onOpenRelay: (String) -> Unit,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onRestore: () -> Unit,
    destination: SettingsDetail = SettingsDetail.Relays,
    health: RelayHealthView? = null,
    review: List<RelayListChange>? = null,
) {
    val lists = state.lists
    val relays = lists?.let(::accountRelays).orEmpty()
    val defaultsInUse = lists != null && lists.usesDefaultRelays()
    val busy = state.busy || state.refresh == RelayListRefresh.Running
    SettingsScaffold(title = stringResource(R.string.relays), onBack = onBack) {
        SettingsList(state = rememberRelaysListState(health?.health, review, lists)) {
            health?.let { relayHealthSection(it, busy, listsLoaded = lists != null) }
            review.orEmpty().forEach { change ->
                item(key = "relay.review.${change.kind.name}") { RelayListChangeCallout(change) }
            }
            // One callout per kind of concern, so an onion relay is never described as an insecure connection.
            relays.map(AccountRelay::attention).distinct().sorted().forEach { attention ->
                val callout = attention.callout() ?: return@forEach
                item {
                    SettingsCallout(
                        text = stringResource(callout.detailRes),
                        modifier = Modifier.testTag(callout.testTag),
                        title = stringResource(callout.titleRes),
                        icon = R.drawable.ic_warning,
                    )
                }
            }
            item(key = "search.Relays.2") { SettingsSection(stringResource(R.string.relay_lists_section)) }
            item(key = "search.Relays.3") {
                SettingsGroup(modifier = Modifier.testTag("relay.publication.group")) {
                    relayPublicationRows(state, onRefresh)
                }
            }
            item(key = "search.Relays.4") { SettingsExplainer(stringResource(relayListsHelpRes(lists))) }
            accountRelaysHeading(relays.size.takeIf { lists != null }, health, busy)
            item(key = "search.Relays.6") {
                SettingsGroup(
                    modifier = Modifier.testTag("relays.group"),
                    destination = destination,
                    surface = "account-relays",
                ) {
                    val sharedNames = relays.sharedNames()
                    relays.forEach { relay ->
                        row(relay.url) { context ->
                            SettingsLink(
                                context = context,
                                title = relay.name,
                                onClick = { onOpenRelay(relay.url) },
                                modifier = Modifier.testTag("relays.row.${relay.url}"),
                                subtitle =
                                    relaySummary(
                                        relay = relay,
                                        health = health?.health,
                                        showAddress = relay.name.lowercase() in sharedNames,
                                    ),
                                explanation = stringResource(R.string.explanation_relays_relay_row),
                                leading = { SettingsLeadingIcon(R.drawable.ic_dns) },
                            )
                        }
                    }
                    actionRow(
                        "add",
                        R.string.add_relay,
                        onAdd,
                        iconRes = R.drawable.ic_add,
                        explanationRes = R.string.explanation_relays_add,
                        enabled = lists != null && !busy,
                    )
                }
            }
            accountRelaysFooter()
            if (review == null) {
                relayRestoreSection(lists != null && !busy, defaultsInUse, onRestore)
            }
        }
    }
}

/**
 * One relay: host, full address, [health] as connection and delivery, its lists, Use-for switches and Remove. A switch
 * in [pendingRoles] shows the state it was set to and says it is still publishing.
 */
@Suppress("LongMethod")
@Composable
internal fun RelayDetailsScreen(
    relay: AccountRelay,
    lists: AccountRelayListsFfi?,
    busy: Boolean,
    onBack: () -> Unit,
    onSetRole: (AccountRelayRole, Boolean) -> Unit,
    onRemove: () -> Unit,
    health: RelayHealthRowFfi? = null,
    pendingRoles: Set<AccountRelayRole> = emptySet(),
) {
    var removeDialog by rememberSaveable(relay.url) { mutableStateOf(false) }
    val blockingRoles =
        relay.roles.filter { role -> lists != null && !canRemoveRelay(lists.relaysFor(role.kind), relay.url) }
    SettingsScaffold(title = stringResource(R.string.relay), onBack = onBack) {
        SettingsList {
            item(key = "search.Relays.10") {
                SettingsGroup(modifier = Modifier.testTag("relay.details.metadata")) {
                    row("name") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.name),
                            relay.name,
                            leading = { SettingsLeadingIcon(R.drawable.ic_dns) },
                        )
                    }
                    row("url") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.url),
                            relay.url,
                            leading = { SettingsLeadingIcon(R.drawable.ic_link) },
                        )
                    }
                    health?.let { relayCheckStatusRows(it) }
                }
            }
            item(key = "search.Relays.11") { SettingsSection(stringResource(R.string.use_for)) }
            item(key = "search.Relays.12") {
                SettingsGroup(modifier = Modifier.testTag("relay.details.roles")) {
                    AccountRelayRole.entries.forEach { role ->
                        switchRow(
                            role.name,
                            titleRes = role.labelRes,
                            checked = role in relay.roles,
                            onCheckedChange = { onSetRole(role, it) },
                            iconRes = role.iconRes,
                            explanationRes = role.explanationRes(),
                            subtitleRes = if (role in pendingRoles) R.string.relay_list_publishing else role.helpRes,
                            enabled = !busy && role !in blockingRoles,
                        )
                    }
                }
            }
            if (blockingRoles.isNotEmpty()) {
                item(key = "search.Relays.13") {
                    SettingsExplainer(
                        stringResource(
                            R.string.relay_remove_last_detail,
                            blockingRoles.map { stringResource(it.labelRes) }.joinToString(),
                        ),
                    )
                }
            }
            item(key = "search.Relays.14") {
                SettingsGroup {
                    actionRow(
                        "remove",
                        R.string.remove_relay,
                        { removeDialog = true },
                        iconRes = R.drawable.ic_delete,
                        explanationRes = R.string.explanation_relays_remove,
                        enabled = !busy && blockingRoles.isEmpty() && relay.roles.isNotEmpty(),
                        destructive = true,
                    )
                }
            }
        }
    }
    if (removeDialog) {
        ConfirmDialog(
            title = stringResource(R.string.remove_named_relay, relay.name),
            message = stringResource(R.string.relay_remove_detail),
            confirmLabel = stringResource(R.string.remove_relay),
            onConfirm = {
                removeDialog = false
                onRemove()
            },
            onDismiss = { removeDialog = false },
            destructive = true,
            confirmModifier =
                Modifier.explainOnLongPress(R.string.remove_relay, R.string.explanation_relays_remove_confirm),
        )
    }
}
