package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountSetupDestinationFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.whiteNoiseInboxRelays
import dev.ipf.whitenoise.android.state.whiteNoiseNip65Relays
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogToggleRow
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import java.net.URI

/** Until MDK has an account, all entry points submit the same choice with their first request. */
internal class DirectoryDraft(
    private val app: WhiteNoiseAppState,
    private val choice: MutableState<Boolean>,
) {
    val restricted get() = choice.value

    /** Submit before looking up an existing identity. */
    suspend fun importKey(identity: String) = app.identityImport.importIdentity(identity, restricted)

    /** Keep the choice through consent to reset an incomplete sign-in. */
    suspend fun recover(identity: String) = app.identityImport.recoverIncompleteIdentitySetup(identity, restricted)

    /** Pass the choice before asking the external signer for the identity. */
    suspend fun loginWithAmber() = app.identityImport.loginWithAmber(restricted)

    /** The sign-up controller owns this value for subsequent retries. */
    fun beginSignUp() {
        if (app.retainedAccountReactivationRef == null) app.profileSignUp.begin(restricted)
    }

    /** A preview reads the deployment configuration without contacting a relay. */
    @Composable
    @Suppress("FunctionNaming")
    fun Action(enabled: Boolean) {
        DirectoryAction(restricted, enabled, { app.marmotIo { directoryPreview(null) } }) { choice.value = it }
    }
}

/** When a saved restriction hides indexers, include potential extras without relabelling any saved relay. */
internal fun MarmotInterface.directoryPreview(
    account: String?,
    declared: List<String> = whiteNoiseNip65Relays,
): List<AccountSetupDestinationFfi> {
    val destinations = accountSetupDestinations(account, declared, whiteNoiseInboxRelays, false)
    if (account == null) return destinations
    val extras = accountSetupDestinations(null, declared, whiteNoiseInboxRelays, false)
    return (destinations + extras.filter { it.optional() }).distinctBy { it.endpoint }
}

/** A relay can serve both roles. Limiting discovery cannot remove an account relay. */
private fun AccountSetupDestinationFfi.optional() = publicIndexer && !declared && !selected

/** A resumed account takes its state only from the controller's MDK read. */
@Composable
@Suppress("FunctionNaming")
internal fun SavedDirectoryAction(
    controller: AccountSetupController,
    state: AccountSetupState,
) {
    val snapshot = state.snapshot ?: return
    if (snapshot.ready || snapshot.cancellationPending || state.editor != null) return
    key(controller) {
        val restricted = state.selectedRelaysOnly
        if (restricted == null) {
            TextButton(onClick = { controller.reconnect() }, enabled = !state.busy) {
                Text(stringResource(R.string.setup_directory_retry))
            }
        } else {
            DirectoryAction(restricted, !state.busy, controller.setupDestinations, controller::reconnect)
        }
    }
}

/** The draft switch does not commit a change when the user dismisses the dialog. */
@Composable
@Suppress("FunctionNaming")
internal fun DirectoryAction(
    restricted: Boolean,
    enabled: Boolean,
    load: suspend () -> List<AccountSetupDestinationFfi>,
    onSave: (Boolean) -> Unit,
) {
    var open by remember(restricted) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.testTag("setup-directory")) {
        Text(stringResource(if (restricted) R.string.setup_directory_limit else R.string.setup_directory))
    }
    if (!open) return
    var limit by remember { mutableStateOf(restricted) }
    var result by remember { mutableStateOf<Result<List<AccountSetupDestinationFfi>>?>(null) }
    LaunchedEffect(result == null) {
        if (result == null) result = runCatchingCancellable { load() }
    }
    WhiteNoiseAlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.setup_directory)) },
        text = {
            when {
                result == null -> CircularProgressIndicator()
                result?.isFailure == true ->
                    TextButton(onClick = { result = null }) { Text(stringResource(R.string.setup_directory_retry)) }
                else -> DirectoryChoices(limit, result?.getOrNull().orEmpty()) { limit = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = result?.isSuccess == true && limit != restricted && enabled,
                onClick = {
                    close {
                        open = false
                        onSave(limit)
                    }
                },
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** List each destination once and never display credentials, query parameters or private paths. */
@Composable
@Suppress("FunctionNaming")
internal fun DirectoryChoices(
    restricted: Boolean,
    destinations: List<AccountSetupDestinationFfi>,
    onChange: (Boolean) -> Unit,
) {
    val (extras, account) = destinations.partition { it.optional() }
    Column(Modifier.whiteNoiseVerticalScroll(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        WhiteNoiseDialogToggleRow(
            title = stringResource(R.string.setup_directory_limit),
            checked = restricted,
            onCheckedChange = onChange,
        )
        Text(stringResource(R.string.setup_directory_explanation))
        DirectoryHosts(stringResource(R.string.setup_directory_account), account)
        DirectoryHosts(stringResource(R.string.setup_directory_extra), extras)
    }
}

/** Some saved endpoints can share a host, even if MDK treats their paths as separate destinations. */
@Composable
@Suppress("FunctionNaming")
private fun DirectoryHosts(
    label: String,
    destinations: List<AccountSetupDestinationFfi>,
) {
    val hosts = destinations.mapNotNull { runCatching { URI(it.endpoint).host }.getOrNull() }.distinct()
    if (hosts.isEmpty()) return
    Text(label, style = MaterialTheme.typography.titleSmall)
    Text(hosts.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
}
