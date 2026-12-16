@file:Suppress("FunctionNaming", "MatchingDeclarationName") // Compose functions and topic-named file.

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ProfileNotificationOverride
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.normalizeTrustedSenderHex
import dev.ipf.whitenoise.android.state.setTrustedFetchSender
import dev.ipf.whitenoise.android.state.syncTrustedFetchPolicy
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsSwitch
import kotlinx.coroutines.launch

/** State of the shared trusted-for-automatic-downloads switch on another person's profile Contact settings. */
internal data class ProfileTrustedSenderRowState(
    val checked: Boolean,
    val enabled: Boolean,
    val unavailable: Boolean,
    val onToggle: (Boolean) -> Unit,
)

/**
 * Resolves the profile Contact settings trusted-sender switch against the active account's shared MDK
 * `trustedFetch` mirror, rejecting writes when the account or runtime has changed (#3375).
 */
@Composable
internal fun rememberProfileTrustedSenderRowState(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
    targetHex: String?,
    targetIsSelf: Boolean,
    busy: Boolean,
): ProfileTrustedSenderRowState? {
    val normalizedTarget = normalizeTrustedSenderHex(targetHex)
    if (accountRef.isNullOrBlank() || normalizedTarget == null || targetIsSelf) return null
    LaunchedEffect(accountRef, runtimeGeneration) { appState.syncTrustedFetchPolicy(accountRef) }
    val raw = appState.runtimeMirrors.trustedFetch.snapshot
    val matchingAccount = raw.accountRef == accountRef
    val ready = matchingAccount && raw.status == TrustedFetchLoadStatus.Ready
    val failed = matchingAccount && raw.status == TrustedFetchLoadStatus.Failed
    val senderBusy = matchingAccount && raw.isSenderBusy(normalizedTarget)
    return ProfileTrustedSenderRowState(
        checked = ready && raw.isSenderTrusted(normalizedTarget),
        enabled = ready && !busy && !senderBusy,
        unavailable = failed,
        onToggle = { trusted ->
            appState.mutationsScope.launch {
                val saved = appState.setTrustedFetchSender(accountRef, normalizedTarget, trusted)
                if (
                    !saved &&
                    appState.activeAccountRef == accountRef &&
                    appState.runtimeGeneration == runtimeGeneration
                ) {
                    appState.present(R.string.trusted_people_save_failed)
                }
            }
        },
    )
}

/** Renders the trusted-for-automatic-downloads row inside `PersonProfileContactSettingsScreen`. */
internal fun SettingsGroupScope.profileTrustedSenderRow(state: ProfileTrustedSenderRowState) {
    row("trusted_auto_download") { row ->
        SettingsSwitch(
            context = row,
            title = stringResource(R.string.profile_trusted_auto_download_title),
            subtitle =
                stringResource(
                    if (state.unavailable) {
                        R.string.profile_trusted_auto_download_unavailable
                    } else {
                        R.string.profile_trusted_auto_download_subtitle
                    },
                ),
            checked = state.checked,
            enabled = state.enabled,
            onCheckedChange = state.onToggle,
            leading = { SettingsLeadingIcon(R.drawable.ic_download) },
            modifier = Modifier.testTag("person_profile.trusted_auto_download"),
        )
    }
}

/** Route wrapper for Contact settings so `ProfileSheet` stays within its method/file size budget. */
@Composable
@Suppress("LongParameterList")
internal fun ProfileContactSettingsRoute(
    appState: WhiteNoiseAppState,
    accountAtOpen: String?,
    runtimeAtOpen: Int,
    hex: String?,
    targetIsSelf: Boolean,
    notificationSelection: ProfileNotificationOverride,
    contactNickname: String?,
    hasPrivateNotes: Boolean,
    busy: Boolean,
    onNotifications: () -> Unit,
    onPrivateDetails: () -> Unit,
    onBack: () -> Unit,
) {
    val notificationSummary =
        profileNotificationSummary(notificationSelection).takeIf {
            accountAtOpen != null && hex != null && !targetIsSelf
        }
    val trustedSender =
        rememberProfileTrustedSenderRowState(
            appState = appState,
            accountRef = accountAtOpen,
            runtimeGeneration = runtimeAtOpen,
            targetHex = hex,
            targetIsSelf = targetIsSelf,
            busy = busy,
        )
    PersonProfileContactSettingsScreen(
        notificationSummary = notificationSummary,
        contactNickname = contactNickname,
        hasPrivateNotes = hasPrivateNotes,
        trustedSender = trustedSender,
        busy = busy,
        onNotifications = onNotifications,
        onPrivateDetails = onPrivateDetails,
        onBack = onBack,
    )
}
