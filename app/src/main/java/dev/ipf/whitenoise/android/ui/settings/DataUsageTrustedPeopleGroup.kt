@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.TrustedFetchPolicySnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.profileDisplayName
import dev.ipf.whitenoise.android.state.refreshTrustedFetchPolicy
import dev.ipf.whitenoise.android.state.setAutomaticFetchSenderAudience
import dev.ipf.whitenoise.android.state.syncTrustedFetchPolicy
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.launch

/** Route wrapper for Data Usage so `SettingsScreen` stays within its file/function size budgets. */
@Composable
internal fun DataUsageDetailRoute(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onDetailChange: (SettingsDetail) -> Unit,
) = DataUsageScreen(
    appState = appState,
    onBack = onBack,
    onOpenHistoryBackups = { onDetailChange(SettingsDetail.HistoryBackups) },
    onOpenManageStorage = { onDetailChange(SettingsDetail.ManageStorage) },
    onOpenTrustedPeople = { onDetailChange(SettingsDetail.TrustedPeople) },
)

/** Resolves a concise human-readable label for the active account so trust scope is unmistakable. */
internal fun activeAccountDisplayLabel(appState: WhiteNoiseAppState): String {
    val active = appState.activeAccount
    val ref = appState.activeAccountRef
    if (active == null) return ref.orEmpty()
    val name = appState.profiles.profileDisplayName(active.accountIdHex)?.takeIf { it.isNotBlank() }
    val short = appState.shortNpub(active.accountIdHex).takeIf { it.isNotBlank() }
    return when {
        name != null && short != null && name != short -> "$name ($short)"
        name != null -> name
        short != null -> short
        else -> active.label
    }
}

/**
 * Data Usage rows for MDK's account-scoped automatic-download sender audience (`All senders` vs
 * `Trusted people only`) and the `Manage trusted people` list screen (#3375).
 */
@Composable
internal fun DataUsageTrustedPeopleGroup(
    appState: WhiteNoiseAppState,
    onOpenTrustedPeople: () -> Unit,
) {
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    LaunchedEffect(accountRef, runtimeGeneration) {
        appState.syncTrustedFetchPolicy(accountRef)
    }
    val rawSnapshot = appState.runtimeMirrors.trustedFetch.snapshot
    val snapshot =
        if (accountRef != null && rawSnapshot.accountRef == accountRef) {
            rawSnapshot
        } else {
            TrustedFetchPolicySnapshot(accountRef = accountRef, status = TrustedFetchLoadStatus.Loading)
        }
    val accountLabel = activeAccountDisplayLabel(appState)
    var showAudiencePicker by rememberSaveable { mutableStateOf(false) }

    SettingsGroup(
        modifier = Modifier.testTag("data_usage.trusted_people.group"),
        destination = SettingsDetail.Data,
        surface = "data-trusted-people",
    ) {
        dataUsageTrustedPeopleRows(
            appState = appState,
            accountRef = accountRef,
            accountLabel = accountLabel,
            snapshot = snapshot,
            onOpenAudiencePicker = { showAudiencePicker = true },
            onOpenTrustedPeople = onOpenTrustedPeople,
        )
    }

    if (showAudiencePicker && accountRef != null && snapshot.status == TrustedFetchLoadStatus.Ready) {
        SenderAudienceChoiceDialog(
            selected = snapshot.senderAudience,
            accountLabel = accountLabel,
            onDismiss = { showAudiencePicker = false },
            onSelect = { chosen ->
                showAudiencePicker = false
                if (chosen != snapshot.senderAudience) {
                    applySenderAudienceChange(appState, accountRef, chosen)
                }
            },
        )
    }
}

@Suppress("LongParameterList")
private fun SettingsGroupScope.dataUsageTrustedPeopleRows(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    accountLabel: String,
    snapshot: TrustedFetchPolicySnapshot,
    onOpenAudiencePicker: () -> Unit,
    onOpenTrustedPeople: () -> Unit,
) {
    row("trusted_audience") { context ->
        SettingsLink(
            context = context,
            title = stringResource(R.string.download_sender_audience),
            value = audienceSummaryLabel(snapshot),
            enabled = accountRef != null && !snapshot.savingAudience,
            onClick = {
                when (snapshot.status) {
                    TrustedFetchLoadStatus.Failed -> appState.refreshTrustedFetchPolicy(accountRef)
                    TrustedFetchLoadStatus.Ready -> onOpenAudiencePicker()
                    TrustedFetchLoadStatus.Loading -> appState.syncTrustedFetchPolicy(accountRef)
                }
            },
            modifier = Modifier.testTag("data_usage.trusted_audience"),
            explanation = stringResource(R.string.explanation_privacy_data_sender_audience),
            leading = { SettingsLeadingIcon(R.drawable.ic_group) },
        )
    }
    row("manage_trusted_people") { context ->
        SettingsLink(
            context = context,
            title = stringResource(R.string.download_manage_trusted_people),
            subtitle = manageTrustedSubtitle(snapshot, accountLabel),
            value = manageTrustedCountValue(snapshot),
            routeKey = SettingsDetail.TrustedPeople,
            enabled = accountRef != null,
            onClick = onOpenTrustedPeople,
            modifier = Modifier.testTag("data_usage.manage_trusted_people"),
            explanation = stringResource(R.string.explanation_privacy_data_manage_trusted_people),
            leading = { SettingsLeadingIcon(R.drawable.ic_person) },
        )
    }
}

private fun applySenderAudienceChange(
    appState: WhiteNoiseAppState,
    accountRef: String,
    chosen: AutoFetchSenderAudienceFfi,
) {
    val launchGeneration = appState.runtimeGeneration
    appState.mutationsScope.launch {
        val saved = appState.setAutomaticFetchSenderAudience(accountRef, chosen)
        if (!saved && appState.activeAccountRef == accountRef && appState.runtimeGeneration == launchGeneration) {
            appState.present(R.string.download_trusted_people_save_failed)
        }
    }
}

@Composable
private fun SenderAudienceChoiceDialog(
    selected: AutoFetchSenderAudienceFfi,
    accountLabel: String,
    onDismiss: () -> Unit,
    onSelect: (AutoFetchSenderAudienceFfi) -> Unit,
) {
    val allLabel = stringResource(R.string.download_sender_audience_all)
    val trustedLabel = stringResource(R.string.download_sender_audience_trusted)
    val allSubtitle = stringResource(R.string.download_sender_audience_all_subtitle)
    val trustedSubtitle = stringResource(R.string.download_sender_audience_trusted_subtitle)
    ChoiceDialog(
        title = stringResource(R.string.download_sender_audience),
        values = listOf(AutoFetchSenderAudienceFfi.ALL_MEMBERS, AutoFetchSenderAudienceFfi.TRUSTED_ONLY),
        selected = selected,
        label = {
            when (it) {
                AutoFetchSenderAudienceFfi.ALL_MEMBERS -> allLabel
                AutoFetchSenderAudienceFfi.TRUSTED_ONLY -> trustedLabel
            }
        },
        subtitle = {
            when (it) {
                AutoFetchSenderAudienceFfi.ALL_MEMBERS -> allSubtitle
                AutoFetchSenderAudienceFfi.TRUSTED_ONLY -> trustedSubtitle
            }
        },
        supportingText = stringResource(R.string.download_sender_audience_help, accountLabel),
        onDismiss = onDismiss,
        onSelect = onSelect,
    )
}

/** Confirmation dialog before pausing automatic attachment downloads. */
@Composable
internal fun DataUsageStopConfirmationDialog(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.download_stop)) },
        text = { Text(stringResource(R.string.download_stop_confirmation)) },
        confirmButton = {
            TextButton(
                onClick = {
                    appState.stopAutomaticAttachmentDownloads()
                    onDismiss()
                },
                modifier = Modifier.testTag("download.stop.confirm"),
            ) { Text(stringResource(R.string.download_stop)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun audienceSummaryLabel(snapshot: TrustedFetchPolicySnapshot): String =
    when {
        snapshot.savingAudience || snapshot.status == TrustedFetchLoadStatus.Loading ->
            stringResource(R.string.download_trusted_people_loading)
        snapshot.status == TrustedFetchLoadStatus.Failed ->
            stringResource(R.string.download_trusted_people_unavailable)
        snapshot.senderAudience == AutoFetchSenderAudienceFfi.TRUSTED_ONLY ->
            stringResource(R.string.download_sender_audience_trusted)
        else -> stringResource(R.string.download_sender_audience_all)
    }

@Composable
private fun manageTrustedCountValue(snapshot: TrustedFetchPolicySnapshot): String =
    when (snapshot.status) {
        TrustedFetchLoadStatus.Loading -> stringResource(R.string.download_trusted_people_loading)
        TrustedFetchLoadStatus.Failed -> stringResource(R.string.download_trusted_people_unavailable)
        TrustedFetchLoadStatus.Ready ->
            pluralStringResource(
                R.plurals.trusted_people_count,
                snapshot.trustedSenders.size,
                snapshot.trustedSenders.size,
            )
    }

@Composable
private fun manageTrustedSubtitle(
    snapshot: TrustedFetchPolicySnapshot,
    accountLabel: String,
): String =
    if (snapshot.isRestricted && snapshot.trustedSenders.isEmpty()) {
        stringResource(R.string.download_trusted_people_empty_restricted)
    } else {
        stringResource(R.string.download_trusted_people_subtitle, accountLabel)
    }
