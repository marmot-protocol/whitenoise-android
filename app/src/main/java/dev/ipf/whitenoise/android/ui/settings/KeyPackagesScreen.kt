package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import dev.ipf.marmotkit.AccountKeyPackageFfi
import dev.ipf.marmotkit.AccountKeyPackageInventoryEntryFfi
import dev.ipf.marmotkit.AccountKeyPackageLocalStateFfi
import dev.ipf.marmotkit.AccountKeyPackageRelayEventFfi
import dev.ipf.marmotkit.DeviceSecurityStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureKeyPackageOwner
import dev.ipf.whitenoise.android.state.deleteKeyPackage
import dev.ipf.whitenoise.android.state.fetchDeviceSecurityStatusOrThrow
import dev.ipf.whitenoise.android.state.fetchKeyPackageInventory
import dev.ipf.whitenoise.android.state.isCurrentKeyPackageOwner
import dev.ipf.whitenoise.android.state.keyPackageRelayHistory
import dev.ipf.whitenoise.android.state.publishNewKeyPackage
import dev.ipf.whitenoise.android.state.republishKeyPackage
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilledTonalButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal enum class KeyPackagesSection {
    Publishing,
    Published,
    Empty,
    PackageList,
}

internal data class KeyPackagesState(
    val sections: List<KeyPackagesSection>,
    val actionsEnabled: Boolean,
    val packageActionsEnabled: Boolean,
    val showLoadingIndicator: Boolean,
    val showRefreshError: Boolean = false,
    val packageCount: Int,
)

/** Keeps loading distinct from a confirmed empty inventory and gates native mutations while working. */
internal fun keyPackagesState(
    hasActiveAccount: Boolean,
    loaded: Boolean,
    loading: Boolean,
    working: Boolean,
    packageCount: Int,
    refreshFailed: Boolean = false,
): KeyPackagesState =
    KeyPackagesState(
        sections =
            buildList {
                add(KeyPackagesSection.Publishing)
                add(KeyPackagesSection.Published)
                if (loaded && packageCount == 0 && !loading) add(KeyPackagesSection.Empty)
                if (packageCount > 0) add(KeyPackagesSection.PackageList)
            },
        actionsEnabled = hasActiveAccount && !loading && !working,
        packageActionsEnabled = !working,
        showLoadingIndicator = loading,
        showRefreshError = refreshFailed,
        packageCount = packageCount,
    )

private const val NOSTR_EVENT_ID_HEX_LENGTH = 64

/** Only relay records with a complete event identifier can target a Nostr deletion. */
internal fun AccountKeyPackageFfi.isRelayDeletionTarget(): Boolean =
    relay &&
        eventIdHex.length == NOSTR_EVENT_ID_HEX_LENGTH &&
        eventIdHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** Published inventory follows the native relay flag, never local retention or a guessed identifier. */
internal fun List<AccountKeyPackageFfi>.relayBacked(): List<AccountKeyPackageFfi> = filter { it.relay }

internal const val KEY_PACKAGES_CONTENT_TAG = "key-packages-content"

/** Shows the active account's KeyPackages and refreshes after acknowledged mutations. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun KeyPackagesScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    loadKeyPackages: suspend (refreshFromNetwork: Boolean) -> List<AccountKeyPackageInventoryEntryFfi> = { refresh ->
        appState.fetchKeyPackageInventory(refresh)
    },
    deleteKeyPackage: suspend (accountRef: String, eventIdHex: String, sourceRelays: List<String>) -> Boolean =
        appState::deleteKeyPackage,
    loadRelayEvents: suspend (refreshFromNetwork: Boolean) -> List<AccountKeyPackageRelayEventFfi> = { refresh ->
        appState.keyPackageRelayHistory(refresh)
    },
    loadDeviceSecurityStatus: suspend () -> DeviceSecurityStatusFfi? = {
        appState.fetchDeviceSecurityStatusOrThrow(null)
    },
) {
    val accountRef = appState.activeAccountRef
    key(accountRef) {
        KeyPackagesScreenForAccount(
            appState = appState,
            accountRef = accountRef,
            onBack = onBack,
            loadKeyPackages = loadKeyPackages,
            deleteKeyPackage = deleteKeyPackage,
            loadRelayEvents = loadRelayEvents,
            loadDeviceSecurityStatus = loadDeviceSecurityStatus,
        )
    }
}

/** Owns one account generation so a switch cancels inventory loads and deletion work. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod") // One account-keyed owner keeps mutation and reload cancellation atomic.
private fun KeyPackagesScreenForAccount(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    onBack: () -> Unit,
    loadKeyPackages: suspend (refreshFromNetwork: Boolean) -> List<AccountKeyPackageInventoryEntryFfi>,
    deleteKeyPackage: suspend (accountRef: String, eventIdHex: String, sourceRelays: List<String>) -> Boolean,
    loadRelayEvents: suspend (refreshFromNetwork: Boolean) -> List<AccountKeyPackageRelayEventFfi>,
    loadDeviceSecurityStatus: suspend () -> DeviceSecurityStatusFfi?,
) {
    val scope = rememberCoroutineScope()
    var inventory by remember { mutableStateOf<List<AccountKeyPackageInventoryEntryFfi>>(emptyList()) }
    var relayEvents by remember { mutableStateOf<List<AccountKeyPackageRelayEventFfi>>(emptyList()) }
    // Without an account no read ever starts, so the readiness is unavailable from the start and never "checking".
    var deviceStatus by remember { mutableStateOf(NoDeviceStatus.takeIf { accountRef == null }) }
    var loading by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var refreshFailed by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<AccountKeyPackageFfi?>(null) }

    /** Reloads inventory, security status, and relay events concurrently while preserving prior data on failure. */
    suspend fun reload(refreshFromNetwork: Boolean = false) {
        loading = true
        try {
            val loadedSnapshot =
                loadKeyPackagesSnapshot(
                    refreshFromNetwork,
                    deviceStatus?.status,
                    loadKeyPackages,
                    loadDeviceSecurityStatus,
                    loadRelayEvents,
                )
            loadedSnapshot.inventory.onSuccess {
                inventory = it
                loaded = true
            }
            deviceStatus = loadedSnapshot.status
            loadedSnapshot.events.onSuccess { relayEvents = it }
            refreshFailed = loadedSnapshot.failed
        } finally {
            loading = false
        }
    }

    LaunchedEffect(accountRef) { if (accountRef != null) reload() }

    val records = inventory.map { it.record }
    val state =
        keyPackagesState(accountRef != null, loaded, loading, working, records.relayBacked().size, refreshFailed)
    KeyPackagesContent(
        state = state,
        packages = records,
        inventory = inventory,
        relayEvents = relayEvents,
        deviceStatus = deviceStatus,
        onBack = onBack,
        onRefresh = { scope.launch { reload(refreshFromNetwork = true) } },
        onRepublish = {
            appState.launchKeyPackagePublication(accountRef, scope, { working = it }, ::reload) {
                appState.republishKeyPackage(it)
            }
        },
        onPublishNew = {
            appState.launchKeyPackagePublication(accountRef, scope, { working = it }, ::reload) {
                appState.publishNewKeyPackage(it)
            }
        },
        onDelete = { if (it.isRelayDeletionTarget()) pendingDelete = it },
    )

    pendingDelete?.let { kp ->
        ConfirmDialog(
            title = stringResource(R.string.delete_key_package_question),
            message = stringResource(R.string.delete_key_package_help),
            confirmLabel = stringResource(R.string.delete),
            onConfirm = {
                launchKeyPackageDeletion(
                    target = pendingDelete,
                    accountRef = accountRef,
                    scope = scope,
                    clearPending = { pendingDelete = null },
                    setWorking = { working = it },
                    deleteKeyPackage = deleteKeyPackage,
                    reload = { reload(refreshFromNetwork = true) },
                )
            },
            onDismiss = { pendingDelete = null },
            destructive = true,
            confirmModifier =
                Modifier.explainOnLongPress(R.string.delete, R.string.explanation_relays_key_package_delete_confirm),
            identity = {
                Text(
                    stringResource(R.string.event_value, IdentityFormatter.short(kp.eventIdHex)),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
        )
    }
}

/** Concurrent reload outcome combining KeyPackage inventory, device security status, and relay events. */
private class KeyPackagesReloadSnapshot(
    val inventory: Result<List<AccountKeyPackageInventoryEntryFfi>>,
    val status: DeviceSecurityReadOutcome,
    val events: Result<List<AccountKeyPackageRelayEventFfi>>,
) {
    val failed: Boolean get() = inventory.isFailure || status.failed || events.isFailure
}

/** Runs inventory, security-status, and relay-event reads concurrently so KeyPackages opens in one round trip. */
private suspend fun loadKeyPackagesSnapshot(
    refreshFromNetwork: Boolean,
    previousStatus: DeviceSecurityStatusFfi?,
    loadKeyPackages: suspend (Boolean) -> List<AccountKeyPackageInventoryEntryFfi>,
    loadDeviceSecurityStatus: suspend () -> DeviceSecurityStatusFfi?,
    loadRelayEvents: suspend (Boolean) -> List<AccountKeyPackageRelayEventFfi>,
): KeyPackagesReloadSnapshot =
    coroutineScope {
        val inventory = async { runCatchingCancellable { loadKeyPackages(refreshFromNetwork) } }
        val status = async { readDeviceSecurityStatus(previousStatus, loadDeviceSecurityStatus) }
        val events = async { runCatchingCancellable { loadRelayEvents(refreshFromNetwork) } }
        KeyPackagesReloadSnapshot(inventory.await(), status.await(), events.await())
    }

/** Runs validated relay KeyPackage deletion and reloads the screen upon confirmed removal. */
private fun launchKeyPackageDeletion(
    target: AccountKeyPackageFfi?,
    accountRef: String?,
    scope: CoroutineScope,
    clearPending: () -> Unit,
    setWorking: (Boolean) -> Unit,
    deleteKeyPackage: suspend (accountRef: String, eventIdHex: String, sourceRelays: List<String>) -> Boolean,
    reload: suspend () -> Unit,
) {
    val validated = target?.takeIf { it.isRelayDeletionTarget() } ?: return
    val owner = accountRef ?: return
    clearPending()
    setWorking(true)
    scope.launch {
        try {
            if (deleteKeyPackage(owner, validated.eventIdHex, validated.sourceRelays)) {
                reload()
            }
        } finally {
            setWorking(false)
        }
    }
}

/** This device's readiness first, then publication controls and the rest of the account's inventory. */
@Composable
@Suppress("LongMethod")
internal fun KeyPackagesContent(
    state: KeyPackagesState,
    packages: List<AccountKeyPackageFfi>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onRepublish: () -> Unit,
    onPublishNew: () -> Unit,
    onDelete: (AccountKeyPackageFfi) -> Unit,
    relayEvents: List<AccountKeyPackageRelayEventFfi> = emptyList(),
    inventory: List<AccountKeyPackageInventoryEntryFfi> =
        packages.map { record ->
            AccountKeyPackageInventoryEntryFfi(
                record = record,
                localState =
                    if (record.local) {
                        AccountKeyPackageLocalStateFfi.OTHER_OWNED
                    } else {
                        AccountKeyPackageLocalStateFfi.NOT_LOCAL
                    },
            )
        },
    deviceStatus: DeviceSecurityReadOutcome? = null,
) {
    val presentation =
        remember(inventory, deviceStatus) {
            buildKeyPackagesPresentation(inventory, deviceStatus?.status)
        }
    SettingsScaffold(
        title = stringResource(R.string.key_packages),
        onBack = onBack,
        modifier = Modifier.testTag(KEY_PACKAGES_CONTENT_TAG),
        topBarActions = {
            SettingsSearchRowReveal("refresh", modifier = Modifier) {
                IconButton(
                    onClick = onRefresh,
                    enabled = state.actionsEnabled,
                    modifier =
                        Modifier
                            .testTag("key_packages.refresh")
                            .explainOnLongPress(
                                R.string.refresh,
                                R.string.explanation_relays_key_packages_refresh,
                            ),
                ) {
                    Icon(painterResource(R.drawable.ic_refresh), contentDescription = stringResource(R.string.refresh))
                }
            }
        },
    ) {
        SettingsList {
            item { SettingsSection(stringResource(R.string.key_package_current_slots)) }
            item {
                KeyPackageDeviceReadinessRow(keyPackageDeviceReadiness(deviceStatus, state.showLoadingIndicator))
            }
            if (state.showLoadingIndicator) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            stringResource(
                                R.string.developer_work_status,
                                stringResource(R.string.developer_refresh_packages),
                                stringResource(R.string.developer_work_running),
                            ),
                            modifier =
                                Modifier
                                    .testTag("key_packages.loading")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                }
            }
            if (state.showRefreshError) {
                item { SettingsExplainer(stringResource(R.string.key_packages_refresh_failed_preserved)) }
            }
            currentDeviceKeyPackageItems(presentation, state.packageActionsEnabled, onDelete)
            item { SettingsSection(stringResource(R.string.publishing)) }
            item(key = "search.KeyPackages.publishing") { PublishingActions(state, onRepublish, onPublishNew) }
            keyPackageInventoryItems(state, presentation, relayEvents, onDelete)
        }
    }
}

/** Republish preserves the native material; the full-width tonal action asks production to rotate it. */
@Composable
private fun PublishingActions(
    state: KeyPackagesState,
    onRepublish: () -> Unit,
    onPublishNew: () -> Unit,
) {
    SettingsGroup(destination = SettingsDetail.KeyPackages, surface = "key-package-publishing-actions") {
        row("republish") { context ->
            SettingsGroupPanel(context) {
                TextButton(
                    onClick = onRepublish,
                    enabled = state.actionsEnabled,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .explainOnLongPress(R.string.republish, R.string.explanation_relays_key_packages_republish),
                ) {
                    Text(stringResource(R.string.republish))
                }
            }
        }
    }
    SettingsExplainer(stringResource(R.string.developer_republish_help))
    SettingsSearchRowReveal("publish_new", modifier = Modifier.fillMaxWidth()) {
        WhiteNoiseFilledTonalButton(
            onClick = onPublishNew,
            enabled = state.actionsEnabled,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Related)
                    .testTag("key_packages.publish")
                    .explainOnLongPress(
                        R.string.developer_publish_new,
                        R.string.explanation_relays_key_packages_publish_new,
                    ),
        ) { Text(stringResource(R.string.developer_publish_new)) }
    }
    SettingsExplainer(stringResource(R.string.developer_rotate_help))
}

/**
 * Runs native key-package publication in the app mutation scope while confining the follow-up UI refresh to the
 * account-keyed screen scope and revalidating ownership before reading the network.
 */
private fun WhiteNoiseAppState.launchKeyPackagePublication(
    accountRef: String?,
    screenScope: CoroutineScope,
    setWorking: (Boolean) -> Unit,
    reload: suspend (Boolean) -> Unit,
    publish: suspend (String) -> Boolean,
) {
    val targetAccount = accountRef ?: return
    val owner = captureKeyPackageOwner(targetAccount) ?: return
    setWorking(true)
    val done = CompletableDeferred<Unit>()
    launchMutation {
        try {
            publish(targetAccount)
        } finally {
            done.complete(Unit)
        }
    }
    screenScope.launch {
        try {
            done.await()
            if (isCurrentKeyPackageOwner(owner)) reload(true)
        } finally {
            setWorking(false)
        }
    }
}
