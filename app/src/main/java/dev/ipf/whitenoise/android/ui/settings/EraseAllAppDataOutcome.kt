@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceEraseResult
import dev.ipf.whitenoise.android.state.EraseAllOutcome
import dev.ipf.whitenoise.android.state.ErasedAccount
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.eraseAllFinishing
import dev.ipf.whitenoise.android.state.finishErasingDevice
import dev.ipf.whitenoise.android.state.hasFocusedEraseWindow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.delay

internal const val ERASE_ALL_APP_DATA_RETRY_TAG = "erase_all_app_data.retry"
internal const val ERASE_ALL_APP_DATA_RETRY_FAILED_TAG = "erase_all_app_data.retry_failed"
internal const val ERASE_ALL_APP_DATA_FINISH_TAG = "erase_all_app_data.finish"
private const val ERASE_FOCUS_RETRY_INTERVAL_MS = 1_000L

/**
 * App-root part of Erase all app data (#3661): the outcome sheet, and the finish of a run whose process died after
 * every account was erased but before Android cleared its data. A retry whose unlock does not go through says why in
 * the report of kept accounts, which stays open (#6219).
 */
@Composable
internal fun EraseAllAppDataChrome(
    appState: WhiteNoiseAppState,
    finish: suspend () -> DeviceEraseResult = { appState.finishErasingDevice() },
) {
    val erase = appState.eraseAllAppData
    // Composed with the chrome, not the sheet, so closing the sheet for a retry does not cancel the credential check.
    // The open kept-accounts report would cover the app's notice, so a retry's failed unlock is told in the report.
    val start =
        rememberEraseAllAppDataStart(appState) { message ->
            if (erase.outcome?.everyAccountErased == false) {
                erase.retryUnlockFailure = message
            } else {
                appState.present(message)
            }
        }
    // Also runs when an outcome sheet closes, so a run whose final account list was unreadable is decided at once
    // instead of being dropped when the user then sets up an account.
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(appState.phase, erase.running, erase.outcome, windowFocused, lifecycle) {
        if (erase.running || erase.outcome != null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var result = resumeEraseAllAppData(appState, onlyWhenIdle = true, finish = finish)
            // Focus can move between dialogs without changing the activity window's focus.
            while (result == EraseResumeResult.AwaitingWindow && appState.eraseAllFinishing) {
                delay(ERASE_FOCUS_RETRY_INTERVAL_MS)
                if (hasFocusedEraseWindow()) {
                    result = resumeEraseAllAppData(appState, onlyWhenIdle = true, finish = finish)
                }
            }
        }
    }
    val outcome = erase.outcome ?: return
    if (outcome.everyAccountErased) {
        EraseAllCleanupSheet(
            outcome = outcome,
            onFinish = { launchFinishEraseAllCleanup(appState, finish = finish) },
            finishUnconfirmed = erase.cleanupFinishUnconfirmed,
            finishing = erase.running,
            awaitingWindow = erase.cleanupFinishAwaitingWindow,
        )
    } else {
        EraseAllKeptAccountsSheet(
            outcome = outcome,
            // The sheet stays up until the credential is accepted and the retry starts, which clears the outcome.
            // Asking again clears the last reason, so a repeated one is announced again.
            onRetry = {
                erase.retryUnlockFailure = null
                start()
            },
            onDismiss = { erase.outcome = null },
            unlockFailure = erase.retryUnlockFailure,
        )
    }
}

/**
 * Shown when some accounts are still on this device: they stay signed in, and Android's data is not cleared, so the
 * user can try again or sign out of them one by one. [unlockFailure] says why the last Retry's unlock did not go
 * through, above Retry and announced politely, since the sheet would cover the app's notice.
 */
@Composable
internal fun EraseAllKeptAccountsSheet(
    outcome: EraseAllOutcome,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    @StringRes unlockFailure: Int? = null,
) {
    val kept = outcome.kept.size
    WhiteNoiseTerminalBottomSheet(onDismiss = onDismiss) { terminal ->
        EraseAllOutcomeContent(
            title =
                if (kept > 0) {
                    pluralStringResource(R.plurals.erase_all_app_data_kept_title, kept, kept)
                } else {
                    stringResource(R.string.erase_all_app_data_unconfirmed_title)
                },
            body = stringResource(R.string.erase_all_app_data_kept_body),
            accounts = outcome.kept + outcome.cleanupUnfinished,
        ) {
            unlockFailure?.let { EraseRetryUnlockFailure(it) }
            WhiteNoiseButton(
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth().testTag(ERASE_ALL_APP_DATA_RETRY_TAG),
            ) {
                ProfileKeyActionLabel(stringResource(R.string.retry), R.drawable.ic_delete)
            }
            OutlinedButton(onClick = { terminal.close(onDismiss) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.close))
            }
        }
    }
}

/**
 * Why the last Retry's unlock did not go through, in an error callout that is announced politely. It scrolls into
 * view when it appears, also when App Lock brings a long report back scrolled to the top.
 */
@Composable
private fun EraseRetryUnlockFailure(
    @StringRes message: Int,
) {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(message) {
        withFrameNanos { }
        requester.bringIntoView()
    }
    WhiteNoiseCallout(
        modifier =
            Modifier
                .bringIntoViewRequester(requester)
                .testTag(ERASE_ALL_APP_DATA_RETRY_FAILED_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite },
        text = stringResource(message),
        icon = R.drawable.ic_error,
        isError = true,
    )
}

/**
 * Shown when every account is gone but some relay or local cleanup did not finish. Finish checks the account list
 * before Android clears its data. The report stays visible through the check so the user can retry if needed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EraseAllCleanupSheet(
    outcome: EraseAllOutcome,
    onFinish: () -> Unit,
    finishUnconfirmed: Boolean = false,
    finishing: Boolean = false,
    awaitingWindow: Boolean = false,
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = {}, dragHandle = null, interactionEnabled = false) {
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(awaitingWindow, windowFocused) {
            if (awaitingWindow && windowFocused) onFinish()
        }
        Spacer(Modifier.height(WhiteNoiseSpacing.FormField))
        EraseAllOutcomeContent(
            title = stringResource(R.string.erase_all_app_data_issues_title),
            body = stringResource(R.string.erase_all_app_data_issues_body),
            accounts = outcome.cleanupUnfinished,
        ) {
            if (finishUnconfirmed) {
                Text(stringResource(R.string.toast_wipe_outcome_unconfirmed), color = MaterialTheme.colorScheme.error)
            }
            WhiteNoiseButton(
                onClick = onFinish,
                enabled = !finishing,
                modifier = Modifier.fillMaxWidth().testTag(ERASE_ALL_APP_DATA_FINISH_TAG),
            ) {
                ProfileKeyActionLabel(stringResource(R.string.erase_all_app_data_finish), R.drawable.ic_delete)
            }
        }
    }
}

@Composable
private fun EraseAllOutcomeContent(
    title: String,
    body: String,
    accounts: List<ErasedAccount>,
    actions: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
        WhiteNoiseSheetHeader(title)
        Column(
            Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSheetInset).padding(bottom = WhiteNoiseSheetInset),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            Text(body)
            accounts.forEach { account -> ErasedAccountReport(account) }
            actions()
        }
    }
}

/** One account in the outcome: its name, whether it is still here, and the cleanup stages that did not finish. */
@Composable
private fun ErasedAccountReport(account: ErasedAccount) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(account.name, style = MaterialTheme.typography.titleSmall)
        if (!account.erased) {
            Text(
                stringResource(R.string.erase_all_app_data_account_kept),
                color = MaterialTheme.colorScheme.error,
            )
        }
        account.report
            ?.stages
            ?.filter { it.hasIssues }
            ?.forEach { stage -> WipeOutcomeStageRow(stage) }
        if (account.report?.otherDevicesNotReached == true) {
            Text(
                stringResource(R.string.wipe_report_other_devices_not_reached),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
