package dev.ipf.whitenoise.android.ui.chats

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RelayWarningSeverityFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.refreshAccountRelayLists
import dev.ipf.whitenoise.android.state.relayListChanges
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.devices.followEventsWhileStarted
import dev.ipf.whitenoise.android.ui.settings.RelayOperationState
import dev.ipf.whitenoise.android.ui.settings.relayOperationState
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.minutes

/** Retains each signed-in account's notices for the lifetime of the runtime. */
internal class ChatRelayNoticesOwner(
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private var runtime: Int? = null
    private var activeAccount: String? = null
    private val signedOut = ChatRelayNotices(now)
    private val byAccount = mutableMapOf<String, ChatRelayNotices>()

    /** Returns the account's own warning, baseline and refresh timer. */
    fun forAccount(
        account: String?,
        runtime: Int,
    ): ChatRelayNotices {
        retainRuntime(runtime)
        return account?.let { byAccount.getOrPut(it) { ChatRelayNotices(now) } } ?: signedOut
    }

    /** Drops removed accounts and closes the previous account's Settings review when switching. */
    fun retainAccounts(
        account: String?,
        signedInAccounts: Collection<String>,
        runtime: Int,
    ) {
        retainRuntime(runtime)
        if (activeAccount != account) activeAccount?.let(byAccount::get)?.closeReview()
        activeAccount = account
        byAccount.keys.removeAll { it != account && it !in signedInAccounts }
    }

    private fun retainRuntime(runtime: Int) {
        if (this.runtime == runtime) return
        this.runtime = runtime
        activeAccount = null
        byAccount.clear()
    }
}

/** The shell's notices, for a screen that shows an account's own relay state; `null` outside the shell. */
internal val LocalChatRelayNotices = staticCompositionLocalOf<ChatRelayNoticesOwner?> { null }

/** One account's transient warning and the list changes it can take into Settings. */
internal class ChatRelayNotices(
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private var nextRefreshAt: Long? = null
    private val healthRead = Mutex()
    private var previous: AccountRelayHealthFfi? = null

    /** Whether this account has been told that its receiving relays are missing. */
    val relaysOverdue = mutableStateOf(false)
    var critical by mutableStateOf(false)
        private set
    var pendingChanges by mutableStateOf(emptyList<RelayListChange>())
        private set
    var review by mutableStateOf<List<RelayListChange>?>(null)
        private set

    /** The last observed differences go with the existing Settings route. An empty review is an Inbox warning. */
    fun openReview() {
        review = pendingChanges
        pendingChanges = emptyList()
    }

    /** Drops the reviewed addresses when the Settings journey ends. */
    fun closeReview() {
        review = null
    }

    /** Reads serialized snapshots and attributes only the recorded local address changes to Settings. */
    suspend fun readHealth(read: suspend () -> RelayHealthObservation?) {
        healthRead.withLock {
            val current = read() ?: return
            critical = current.health.warnings.any { it.severity == RelayWarningSeverityFfi.CRITICAL }
            val baseline = previous
            previous = current.health
            if (baseline == null) return

            val observed = relayListChanges(baseline, current.health)
            if (observed.isEmpty()) return
            val pending = pendingChanges.associateBy { it.kind }.toMutableMap()
            observed.forEach { change ->
                val kind = change.kind
                val netChange = change.withPending(pending[kind], current.localEdits[kind])
                if (netChange == null) pending.remove(kind) else pending[kind] = netChange
            }
            pendingChanges = pending.values.toList()
        }
    }

    /** A foreground event can refresh only after the previous attempt's window has passed. */
    fun refreshDue(): Boolean = nextRefreshAt?.let { now() >= it } ?: true

    /** Keeps network checks infrequent and allows a later retry after failure or cancellation. */
    suspend fun refreshIfDue(refresh: suspend () -> Boolean) {
        if (!refreshDue()) return
        nextRefreshAt = now() + 2.minutes.inWholeMilliseconds
        if (refresh()) nextRefreshAt = now() + 15.minutes.inWholeMilliseconds
    }
}

/** Native relay health paired with the net local address changes since the previous read. */
internal data class RelayHealthObservation(
    val health: AccountRelayHealthFfi,
    val localEdits: Map<RelayListKind, RelayListChange> = emptyMap(),
)

/** Owns the relay watchers only while the account's Chats route is visible. */
@Composable
internal fun ObserveChatRelayNotices(
    appState: WhiteNoiseAppState,
    notices: ChatRelayNotices,
    chatsVisible: Boolean,
) {
    val account = appState.activeAccountRef
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(notices, chatsVisible, lifecycle) {
        if (account == null || !chatsVisible) return@LaunchedEffect
        val operations = appState.relayOperationState(account)
        appState.followEventsWhileStarted(
            lifecycle,
            matches = { it is MarmotEventFfi.RelayHealthChanged && it.accountLabel == account },
        ) { next ->
            notices.readAccountHealth(appState, account, operations)
            while (next?.invoke() != null) notices.readAccountHealth(appState, account, operations)
        }
    }
    LaunchedEffect(notices, chatsVisible, lifecycle) {
        if (account == null || !chatsVisible) return@LaunchedEffect
        val operations = appState.relayOperationState(account)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val onlineSignals = appState.connectivitySignals.map { !it.hasConfirmedNoInternet }.distinctUntilChanged()
            onlineSignals.collectLatest { online ->
                if (!online || !notices.refreshDue()) return@collectLatest
                // Establish the local baseline even when the network attempt wins the startup race.
                notices.readAccountHealth(appState, account, operations)
                operations.readIfIdle {
                    notices.refreshIfDue { appState.refreshAccountRelayLists(account) != null }
                }
                // Earlier batches may have saved an update even if a later request failed.
                notices.readAccountHealth(appState, account, operations)
            }
        }
    }
}

/** Reads the typed Inbox warnings off the UI thread, without dialing or authenticating to any relay. */
private suspend fun ChatRelayNotices.readAccountHealth(
    appState: WhiteNoiseAppState,
    account: String,
    operations: RelayOperationState,
) {
    readHealth {
        snapshotFlow { operations.busy }.first { !it }
        val edits = operations.localEdits
        val health = runCatchingCancellable { appState.marmotIo { accountRelayHealth(account) } }.getOrNull()
        health
            ?.takeIf { !operations.busy && edits === operations.localEdits }
            ?.let {
                operations.clearListEdits()
                RelayHealthObservation(it, edits)
            }
    }
}

private val RelayNoticeIconSize = 20.dp

/** Visual styling resolved for [ChatRelayWarningBanner] from theme and warning severity. */
private class RelayBannerPalette(
    amoled: Boolean,
    critical: Boolean,
    scheme: ColorScheme,
    amoledBorder: BorderStroke?,
) {
    private val errorCard = !amoled && critical
    val container =
        when {
            amoled -> scheme.surface
            critical -> scheme.errorContainer
            else -> scheme.surfaceContainerHigh
        }
    val content = if (errorCard) scheme.onErrorContainer else scheme.onSurface
    val secondary = if (errorCard) scheme.onErrorContainer else scheme.onSurfaceVariant
    val accent = if (errorCard) scheme.onErrorContainer else scheme.error
    val border = if (amoled && critical) BorderStroke(1.dp, scheme.error) else amoledBorder
}

/** Compact tappable notice strip for a critical Inbox problem or observed relay-list change above the chat list. */
@Composable
internal fun ChatRelayWarningBanner(
    critical: Boolean,
    changed: Boolean,
    onReview: () -> Unit,
) {
    if (!critical && !changed) return
    val palette =
        RelayBannerPalette(
            amoled = isAmoledSurfaceTheme(),
            critical = critical,
            scheme = MaterialTheme.colorScheme,
            amoledBorder = amoledOutlineBorder(),
        )
    val title = stringResource(if (changed) R.string.chats_relay_list_changed else R.string.chats_inbox_relay_warning)
    val detail =
        stringResource(
            when {
                critical && changed -> R.string.chats_changed_inbox_relay_warning_detail
                critical -> R.string.chats_inbox_relay_warning_detail
                else -> R.string.chats_relay_list_changed_detail
            },
        )
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                    vertical = WhiteNoiseSpacing.NoticeVerticalInset,
                ).testTag("chats.relay.warning"),
        color = palette.container,
        contentColor = palette.content,
        shape = MaterialTheme.shapes.medium,
        border = palette.border,
    ) {
        val reviewLabel = stringResource(R.string.relay_review_action)
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = reviewLabel, role = Role.Button, onClick = onReview)
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceMd)
                    .testTag("chats.relay.review")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(if (critical) R.drawable.ic_error else R.drawable.ic_warning),
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(RelayNoticeIconSize),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = palette.secondary)
            }
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = palette.secondary)
        }
    }
}
