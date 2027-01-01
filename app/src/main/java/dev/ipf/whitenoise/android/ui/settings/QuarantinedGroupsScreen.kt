package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.QuarantineRecoveryOutcome
import dev.ipf.whitenoise.android.state.QuarantinedGroupsController
import dev.ipf.whitenoise.android.state.QuarantinedGroupsUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.quarantinedGroupsAccess
import dev.ipf.whitenoise.android.state.signedInAccountEligible
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Observable account and runtime generation changes replace the screen's controller. */
@Composable
internal fun rememberQuarantinedGroupsController(appState: WhiteNoiseAppState): QuarantinedGroupsController {
    val scope = rememberCoroutineScope()
    val eligible = appState.signedInAccountEligible()
    val controller =
        remember(appState.activeAccountRef, appState.runtimeGeneration, appState.developerMode, eligible) {
            QuarantinedGroupsController(appState.quarantinedGroupsAccess(), scope)
        }
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(controller) { controller.refresh() }
    return controller
}

/** The Developer Tools subtitle performs one native read per observable owner. */
@Composable
internal fun rememberQuarantinedGroupsSummary(appState: WhiteNoiseAppState): String {
    val eligible = appState.signedInAccountEligible()
    val state by key(appState.activeAccountRef, appState.runtimeGeneration, eligible) {
        produceState(QuarantinedGroupsUiState(loading = true)) {
            val access = appState.quarantinedGroupsAccess()
            value =
                if (access == null) {
                    QuarantinedGroupsUiState(available = false)
                } else {
                    try {
                        val rows = access.load()
                        if (access.isCurrent()) {
                            QuarantinedGroupsUiState(loaded = true, rows = rows)
                        } else {
                            QuarantinedGroupsUiState(available = false)
                        }
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        currentCoroutineContext().ensureActive()
                        val current = access.isCurrent()
                        QuarantinedGroupsUiState(available = current, loadFailed = current)
                    } catch (_: Exception) {
                        QuarantinedGroupsUiState(loadFailed = true)
                    }
                }
        }
    }
    return quarantinedGroupsSummary(state)
}

/** Hosts the Quarantined groups screen bound to [appState]'s active account and runtime. */
@Composable
internal fun QuarantinedGroupsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val controller = rememberQuarantinedGroupsController(appState)
    val state by controller.state.collectAsState()
    QuarantinedGroupsContent(state, onBack, controller::refresh, controller::recover)
}

/** One-line summary of quarantined group availability, loading, failure, or count. */
@Composable
internal fun quarantinedGroupsSummary(state: QuarantinedGroupsUiState): String =
    when {
        !state.available -> stringResource(R.string.quarantine_unavailable)
        state.loading -> stringResource(R.string.quarantine_loading)
        state.loadFailed -> stringResource(R.string.quarantine_load_failed)
        state.loaded -> stringResource(R.string.quarantine_count, state.rows.size)
        else -> stringResource(R.string.quarantine_loading)
    }

/** The guidance shown under a quarantined group for its coarse [reason]. */
internal fun quarantineGuidance(reason: AppGroupHydrationQuarantineReasonFfi): Int =
    when (reason) {
        AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED -> R.string.quarantine_stored_state
        AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_GROUP_MISSING -> R.string.quarantine_missing_state
        AppGroupHydrationQuarantineReasonFfi.MEMBER_VALIDATION_FAILED -> R.string.quarantine_member_validation
        AppGroupHydrationQuarantineReasonFfi.GROUP_RECORD_LOAD_FAILED -> R.string.quarantine_group_record
        AppGroupHydrationQuarantineReasonFfi.PENDING_COMMIT_RECOVERY_FAILED -> R.string.quarantine_pending_commit
        AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED -> R.string.quarantine_rewind_restore
        AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE -> R.string.quarantine_unsupported_ciphersuite
    }

/**
 * Whether Retry can help a group quarantined for [reason]. MDK retries a failed rewind restore only when the
 * account reopens. A group with unsupported encryption needs a runtime that supports its ciphersuite.
 */
internal fun quarantineRetryable(reason: AppGroupHydrationQuarantineReasonFfi): Boolean =
    when (reason) {
        AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED,
        AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_GROUP_MISSING,
        AppGroupHydrationQuarantineReasonFfi.MEMBER_VALIDATION_FAILED,
        AppGroupHydrationQuarantineReasonFfi.GROUP_RECORD_LOAD_FAILED,
        AppGroupHydrationQuarantineReasonFfi.PENDING_COMMIT_RECOVERY_FAILED,
        -> true
        AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED,
        AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE,
        -> false
    }

/** Status banner copy for a completed [outcome] of retrying group recovery. */
internal fun quarantineOutcome(outcome: QuarantineRecoveryOutcome): Int =
    when (outcome) {
        QuarantineRecoveryOutcome.Recovered -> R.string.quarantine_recovered
        QuarantineRecoveryOutcome.StillQuarantined -> R.string.quarantine_still_quarantined
        QuarantineRecoveryOutcome.Failed -> R.string.quarantine_retry_failed
    }

/** Quarantined groups list with an in-place Refresh action (no chevron) and per-group recovery rows. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuarantinedGroupsContent(
    state: QuarantinedGroupsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onRecover: (String) -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.quarantined_groups), onBack = onBack) {
        PullToRefreshBox(
            isRefreshing = state.loading,
            onRefresh = { if (state.available && !state.busy) onRefresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            SettingsList(modifier = Modifier.testTag("quarantine.list")) {
                item { SettingsExplainer(stringResource(R.string.quarantine_explanation)) }
                item {
                    SettingsGroup(
                        destination = SettingsDetail.QuarantinedGroups,
                        surface = "quarantine-controls",
                    ) {
                        row("refresh") { context ->
                            SettingsAction(
                                context = context,
                                title = stringResource(R.string.quarantine_refresh),
                                explanation = stringResource(R.string.explanation_quarantine_refresh),
                                onClick = onRefresh,
                                subtitle = quarantinedGroupsSummary(state),
                                enabled = state.available && !state.busy,
                                modifier = Modifier.testTag("quarantine.refresh"),
                                leading =
                                    if (state.loading) {
                                        {
                                            CircularProgressIndicator(
                                                Modifier.size(SettingsRowDefaults.LeadingIconSize),
                                            )
                                        }
                                    } else {
                                        { SettingsLeadingIcon(R.drawable.ic_refresh) }
                                    },
                            )
                        }
                    }
                }
                quarantineCallouts(state)
                quarantineRows(state, onRecover)
            }
        }
    }
}

private fun LazyListScope.quarantineCallouts(state: QuarantinedGroupsUiState) {
    val loadedWithoutError = state.loaded && !state.loadFailed
    if (loadedWithoutError && state.rows.isEmpty() && !state.loading) {
        item { SettingsCallout(stringResource(R.string.quarantine_empty), Modifier.testTag("quarantine.empty")) }
    }
    if (state.loadFailed) {
        item {
            SettingsCallout(
                text = stringResource(R.string.quarantine_load_failed),
                isError = true,
                modifier = Modifier.testTag("quarantine.error"),
            )
        }
    }
    state.outcome?.let { outcome ->
        item {
            SettingsCallout(
                text = stringResource(quarantineOutcome(outcome)),
                isError = outcome == QuarantineRecoveryOutcome.Failed,
                modifier = Modifier.testTag("quarantine.outcome").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** Shows each quarantined group with reason-specific guidance and offers Retry where it can help. */
private fun LazyListScope.quarantineRows(
    state: QuarantinedGroupsUiState,
    onRecover: (String) -> Unit,
) {
    state.rows.forEach { entry ->
        item(key = entry.groupId) {
            val group = stringResource(R.string.quarantine_group, IdentityFormatter.short(entry.groupId))
            val guidance = stringResource(quarantineGuidance(entry.reason))
            SettingsGroup {
                if (!quarantineRetryable(entry.reason)) {
                    row("reopen") { context ->
                        val explanation =
                            if (entry.reason == AppGroupHydrationQuarantineReasonFfi.UNSUPPORTED_CIPHERSUITE) {
                                guidance
                            } else {
                                stringResource(R.string.explanation_relays_quarantine_reopen)
                            }
                        SettingsValue(
                            context,
                            group,
                            guidance,
                            Modifier.testTag("quarantine.reopen"),
                            leading = { SettingsLeadingIcon(R.drawable.ic_gpp_maybe) },
                            explanation = explanation,
                        )
                    }
                } else {
                    row("recovery") { context ->
                        SettingsAction(
                            context = context,
                            title = stringResource(R.string.quarantine_retry),
                            explanation = stringResource(R.string.explanation_quarantine_retry),
                            subtitle = group + "\n" + guidance,
                            onClick = { onRecover(entry.groupId) },
                            enabled = state.available && state.loaded && !state.busy,
                            leading =
                                if (state.recoveringGroup == entry.groupId) {
                                    { CircularProgressIndicator(Modifier.size(SettingsRowDefaults.LeadingIconSize)) }
                                } else {
                                    { SettingsLeadingIcon(R.drawable.ic_restart_alt) }
                                },
                            modifier = Modifier.testTag("quarantine.recover"),
                        )
                    }
                }
            }
        }
    }
}
