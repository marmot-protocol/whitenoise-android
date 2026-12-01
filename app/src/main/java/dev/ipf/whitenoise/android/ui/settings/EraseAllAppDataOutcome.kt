@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.EraseAllOutcome
import dev.ipf.whitenoise.android.state.ErasedAccount
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountsLeftAfterErase
import dev.ipf.whitenoise.android.state.eraseAllFinishing
import dev.ipf.whitenoise.android.state.forgetEraseAllFinishing
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val ERASE_ALL_APP_DATA_RETRY_TAG = "erase_all_app_data.retry"
internal const val ERASE_ALL_APP_DATA_FINISH_TAG = "erase_all_app_data.finish"

/**
 * App-root part of Erase all app data (#3661): the outcome sheet, and the finish of a run whose process died after
 * every account was erased but before Android cleared its data.
 */
@Composable
internal fun EraseAllAppDataChrome(appState: WhiteNoiseAppState) {
    val erase = appState.eraseAllAppData
    // Composed with the chrome, not the sheet, so closing the sheet for a retry does not cancel the credential check.
    val start = rememberEraseAllAppDataStart(appState)
    LaunchedEffect(appState.phase) {
        if (erase.running || erase.outcome != null || !appState.eraseAllFinishing) return@LaunchedEffect
        when (appState.phase) {
            AppPhase.Onboarding ->
                when (appState.accountsLeftAfterErase()) {
                    false -> finishOrReport(appState)
                    true -> appState.forgetEraseAllFinishing()
                    // An unreadable list decides nothing; a later launch reads it again.
                    null -> Unit
                }
            AppPhase.Ready -> appState.forgetEraseAllFinishing()
            else -> Unit
        }
    }
    val outcome = erase.outcome ?: return
    if (outcome.everyAccountErased) {
        EraseAllCleanupSheet(
            outcome = outcome,
            onFinish = {
                erase.outcome = null
                finishOrReport(appState)
            },
        )
    } else {
        EraseAllKeptAccountsSheet(
            outcome = outcome,
            // The sheet stays up until the credential is accepted and the retry starts, which clears the outcome.
            onRetry = start,
            onDismiss = { erase.outcome = null },
        )
    }
}

/**
 * Shown when some accounts are still on this device: they stay signed in, and Android's data is not cleared, so the
 * user can try again or sign out of them one by one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EraseAllKeptAccountsSheet(
    outcome: EraseAllOutcome,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheetState, sheetState)
    val kept = outcome.kept.size
    WhiteNoiseModalBottomSheet(onDismissRequest = { terminal.close(onDismiss) }, sheetState = sheetState) {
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
 * Shown when every account is gone but some relay or local cleanup did not finish. Android's data is cleared when it
 * closes, however it closes, so the app never stays half-erased.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EraseAllCleanupSheet(
    outcome: EraseAllOutcome,
    onFinish: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheetState, sheetState)
    WhiteNoiseModalBottomSheet(onDismissRequest = { terminal.close(onFinish) }, sheetState = sheetState) {
        EraseAllOutcomeContent(
            title = stringResource(R.string.erase_all_app_data_issues_title),
            body = stringResource(R.string.erase_all_app_data_issues_body),
            accounts = outcome.cleanupUnfinished,
        ) {
            WhiteNoiseButton(
                onClick = { terminal.close(onFinish) },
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
    }
}
