@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.defaultConversationRelays
import dev.ipf.whitenoise.android.state.loadAccountRelayLists
import dev.ipf.whitenoise.android.state.normalizeRelayUrls
import dev.ipf.whitenoise.android.state.setDefaultConversationRelays
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.group.GroupRelayAddField
import dev.ipf.whitenoise.android.ui.group.GroupRelayDraft
import dev.ipf.whitenoise.android.ui.group.GroupRelayDraftRows
import dev.ipf.whitenoise.android.ui.group.groupRelayDraftOf
import dev.ipf.whitenoise.android.ui.group.remove
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The account's founding relays for new chats (mdk#1369): a row showing whether custom relays are set, opening a sheet
 * that edits them. Stored on this device only; existing chats keep their own relays, which admins change per chat.
 */
@Composable
internal fun DefaultChatRelaysGroup(appState: WhiteNoiseAppState) {
    val account = appState.activeAccountRef
    // Bumped on save so the row re-reads the stored list.
    var revision by remember(account) { mutableIntStateOf(0) }
    val custom = remember(account, revision) { appState.defaultConversationRelays(account) }
    var open by rememberSaveable(account) { mutableStateOf(false) }
    SettingsGroup(modifier = Modifier.testTag(DEFAULT_CHAT_RELAYS_GROUP_TAG)) {
        row("default_chat_relays") { context ->
            SettingsLink(
                context = context,
                title = stringResource(R.string.default_chat_relays),
                subtitle =
                    custom?.let { pluralStringResource(R.plurals.default_chat_relays_custom, it.size, it.size) }
                        ?: stringResource(R.string.default_chat_relays_builtin),
                explanation = stringResource(R.string.default_chat_relays_explanation),
                onClick = { open = true },
                enabled = account != null,
                leading = { SettingsLeadingIcon(R.drawable.ic_dns) },
            )
        }
    }
    if (open && account != null) {
        DefaultChatRelaysSheet(
            appState = appState,
            account = account,
            custom = custom,
            onDone = {
                revision++
                open = false
            },
        )
    }
}

/** Edits the founding list, starting from the stored one or else MDK's configured relays. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DefaultChatRelaysSheet(
    appState: WhiteNoiseAppState,
    account: String,
    custom: List<String>?,
    onDone: () -> Unit,
) {
    var builtin by remember(account) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(account) {
        builtin =
            appState
                .loadAccountRelayLists(account)
                ?.defaultRelays
                ?.let(::normalizeRelayUrls)
                .orEmpty()
    }
    var draft by remember(account, builtin) {
        mutableStateOf<GroupRelayDraft?>((custom ?: builtin)?.let(::groupRelayDraftOf))
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    WhiteNoiseModalBottomSheet(onDismissRequest = onDone, sheetState = sheet) {
        Column(Modifier.fillMaxWidth()) {
            WhiteNoiseSheetHeader(title = stringResource(R.string.default_chat_relays), onClose = onDone)
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                SettingsExplainer(stringResource(R.string.default_chat_relays_explanation))
                draft?.let { current ->
                    GroupRelayDraftRows(current, enabled = true) { draft = current.remove(it) }
                    GroupRelayAddField(current, enabled = true) { draft = it }
                }
            }
            SettingsBottomAction(color = MaterialTheme.colorScheme.surfaceContainerLow, elevated = false) {
                Row(horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                    WhiteNoiseOutlinedButton(
                        onClick = {
                            appState.setDefaultConversationRelays(emptyList(), account)
                            onDone()
                        },
                        modifier = Modifier.weight(1f).testTag(DEFAULT_CHAT_RELAYS_RESET_TAG),
                        enabled = custom != null,
                    ) { Text(stringResource(R.string.default_chat_relays_reset)) }
                    WhiteNoiseButton(
                        onClick = {
                            draft?.let { appState.setDefaultConversationRelays(it.relays, account) }
                            onDone()
                        },
                        modifier = Modifier.weight(1f).testTag(DEFAULT_CHAT_RELAYS_SAVE_TAG),
                        enabled = draft?.relays?.isNotEmpty() == true,
                    ) { Text(stringResource(R.string.save)) }
                }
            }
        }
    }
}

internal const val DEFAULT_CHAT_RELAYS_GROUP_TAG = "settings.account.default_chat_relays"
internal const val DEFAULT_CHAT_RELAYS_SAVE_TAG = "settings.default_chat_relays.save"
internal const val DEFAULT_CHAT_RELAYS_RESET_TAG = "settings.default_chat_relays.reset"
