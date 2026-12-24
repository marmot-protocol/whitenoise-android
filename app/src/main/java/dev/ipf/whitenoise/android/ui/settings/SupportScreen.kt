@file:Suppress("MatchingDeclarationName") // The screen owns its small presentation state declaration.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAcceptableRelayUrl
import dev.ipf.whitenoise.android.state.isPublishingAccountSetup
import dev.ipf.whitenoise.android.state.loadAccountRelayLists
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Configuration evidence only: connection, KeyPackage and invitation readiness remain with the
 * ordinary Message flow.
 */
internal enum class SupportRelayState { Loading, Unavailable, Missing, Configured }

/** Reads the account's native receiving list; bootstrap or another account's connected relay count is not evidence. */
internal fun supportRelayState(lists: AccountRelayListsFfi?): SupportRelayState =
    when {
        lists == null -> SupportRelayState.Unavailable
        MissingRelayListKindFfi.INBOX in lists.missing -> SupportRelayState.Missing
        lists.inbox.relays.none(::isAcceptableRelayUrl) -> SupportRelayState.Missing
        else -> SupportRelayState.Configured
    }

/**
 * Explains the canonical support contact before the user explicitly opens an existing DM or the normal
 * profile flow.
 */
@Suppress("CyclomaticComplexMethod")
@Composable
// Relay loading and tap-time account/chat checks belong to the same support-screen state owner.
internal fun SupportScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenSupportChat: (ChatListItem) -> Unit,
    onRelays: () -> Unit,
    loadRelayLists: suspend (String) -> AccountRelayListsFfi? = appState::loadAccountRelayLists,
    existingChat: (String) -> ChatListItem? = appState::existingDirectChat,
    presentProfile: ((String) -> Unit)? = null,
    isPublishingSetup: suspend (String) -> Boolean = appState::isPublishingAccountSetup,
) {
    val account = appState.activeAccountRef
    var relayState by remember(appState, account) { mutableStateOf(SupportRelayState.Loading) }
    var refresh by remember(appState, account) { mutableIntStateOf(0) }
    val hasExistingChat = account != null && existingChat(SupportContact.NPUB) != null
    // Saved, so that coming back from the relays page does not start the wait for a new account's setup again.
    var setupOverdue by rememberSaveable(account) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(appState, account, refresh) {
        if (account == null) return@LaunchedEffect
        relayState = SupportRelayState.Loading
        watchReceivingRelays(account, loadRelayLists, isPublishingSetup, lifecycle, setupOverdue) { state ->
            if (appState.activeAccountRef == account) {
                relayState = state
                setupOverdue = state == SupportRelayState.Missing
            }
        }
    }
    SupportContent(
        hasAccount = account != null,
        hasExistingChat = hasExistingChat,
        relayState = relayState,
        busy = appState.signOutInProgress,
        onBack = { if (!appState.signOutInProgress) onBack() },
        onRelays = { if (!appState.signOutInProgress) onRelays() },
        onRetry = { if (!appState.signOutInProgress) refresh++ },
        onStart = { origin ->
            // Re-read both ownership and canonical chat selection at the actual tap boundary.
            if (account != null && appState.activeAccountRef == account && !appState.signOutInProgress) {
                val existing = existingChat(SupportContact.NPUB)
                if (existing != null) {
                    onOpenSupportChat(existing)
                } else if (relayState == SupportRelayState.Configured) {
                    if (presentProfile != null) {
                        presentProfile(SupportContact.NPUB)
                    } else {
                        appState.presentProfile(SupportContact.NPUB, origin = origin)
                    }
                }
            }
        },
    )
}

/** Explains the relay state. Only a finished check asks for attention, as a new account can take a while to set up. */
@Composable
private fun SupportRelayCallout(relayState: SupportRelayState) {
    val checking = relayState == SupportRelayState.Loading
    SettingsCallout(
        title = if (checking) null else stringResource(R.string.support_relays_attention),
        icon = if (checking) R.drawable.ic_info else R.drawable.ic_warning,
        text =
            stringResource(
                when (relayState) {
                    SupportRelayState.Loading -> R.string.support_relays_loading
                    SupportRelayState.Unavailable -> R.string.support_relays_unavailable
                    else -> R.string.support_receiving_relay_required
                },
            ),
        modifier = Modifier.padding(top = WhiteNoiseSpacing.Section).testTag("support.relay_status"),
    )
}

/** Keep the team introduction and start action together, with relay recovery when needed. */
@Suppress("LongMethod")
@Composable
internal fun SupportContent(
    hasAccount: Boolean,
    hasExistingChat: Boolean,
    relayState: SupportRelayState,
    busy: Boolean,
    onBack: () -> Unit,
    onStart: (Rect?) -> Unit,
    onRelays: () -> Unit,
    onRetry: () -> Unit,
) {
    val canStart = hasAccount && (hasExistingChat || relayState == SupportRelayState.Configured)
    SettingsScaffold(title = stringResource(R.string.first_run_say_hi_team), onBack = onBack) {
        SettingsList {
            item(key = "search.SupportScreen.1") {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = WhiteNoiseSpacing.Section)
                        .padding(top = WhiteNoiseSpacing.Section),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_white_noise_mark),
                        contentDescription = null,
                        modifier = Modifier.size(72.dp, 56.dp),
                    )
                    Text(
                        stringResource(R.string.support_contact_title),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(R.string.support_contact_explainer),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            if (!hasAccount) {
                item(key = "search.SupportScreen.2") {
                    SettingsCallout(text = stringResource(R.string.no_active_account_period))
                }
            } else if (!hasExistingChat && relayState != SupportRelayState.Configured) {
                item(key = "search.SupportScreen.3") {
                    SupportRelayCallout(relayState)
                }
                if (relayState != SupportRelayState.Loading) {
                    item(key = "search.SupportScreen.4") {
                        SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.Related)) {
                            linkRow(
                                "relays",
                                R.string.support_open_relays,
                                onRelays,
                                iconRes = R.drawable.ic_settings_cell_tower,
                                explanationRes = R.string.explanation_organize_support_relays,
                                subtitleRes = R.string.support_relays_review,
                                modifier = Modifier.testTag("support.relays"),
                                enabled = !busy,
                                routeKey = SettingsDetail.SupportRelays,
                            )
                            if (relayState == SupportRelayState.Unavailable) {
                                linkRow(
                                    "retry",
                                    R.string.retry,
                                    onRetry,
                                    iconRes = R.drawable.ic_replay,
                                    explanationRes = R.string.explanation_organize_support_retry,
                                    modifier = Modifier.testTag("support.retry"),
                                    enabled = !busy,
                                )
                            }
                        }
                    }
                }
            }
            item(key = "search.SupportScreen.5") {
                val (startModifier, startClick) = rememberMeasuredControlClick(onStart)
                val startLabel = stringResource(R.string.start_chat)
                WhiteNoiseButton(
                    onClick = startClick,
                    enabled = canStart && !busy,
                    modifier =
                        Modifier
                            .padding(
                                horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                                vertical = WhiteNoiseSpacing.Section,
                            ).fillMaxWidth()
                            .then(startModifier)
                            .testTag("support.start")
                            .explainOnLongPress(startLabel, R.string.explanation_organize_support_start),
                ) { Text(startLabel) }
            }
        }
    }
}
