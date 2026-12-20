package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.BlockOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.setUserBlocked
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val BLOCKED_USERS_CONTENT_TAG = "blocked-users-content"

/** Lists the active account's blocked users from MDK's live block list and unblocks from each row. */
@Suppress("FunctionNaming")
@Composable
internal fun BlockedUsersScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val mirror = appState.runtimeMirrors.blocks
    var busyUser by remember { mutableStateOf<String?>(null) }
    SettingsScaffold(title = stringResource(R.string.blocked_users), onBack = onBack) {
        SettingsList(
            modifier = Modifier.testTag(BLOCKED_USERS_CONTENT_TAG),
            verticalArrangement = Arrangement.Top,
        ) {
            item(key = "blocked_users.detail") { SettingsExplainer(stringResource(R.string.blocked_users_detail)) }
            when {
                !mirror.available ->
                    item(key = "blocked_users.unavailable") {
                        SettingsExplainer(
                            stringResource(R.string.block_list_unavailable),
                            modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
                        )
                    }
                mirror.users.isEmpty() ->
                    item(key = "blocked_users.empty") {
                        SettingsExplainer(
                            stringResource(R.string.blocked_users_empty),
                            modifier = Modifier.padding(top = WhiteNoiseSpacing.Related),
                        )
                    }
                else ->
                    blockedUsersItems(
                        appState = appState,
                        users = mirror.users,
                        busyUser = busyUser,
                        onUnblock = { user ->
                            val account = appState.activeAccountRef ?: return@blockedUsersItems
                            busyUser = user.publicKey
                            appState.launchMutation {
                                try {
                                    val outcome = appState.setUserBlocked(account, user.publicKey, blocked = false)
                                    blockOutcomeMessage(outcome)?.let(appState::present)
                                } finally {
                                    busyUser = null
                                }
                            }
                        },
                    )
            }
        }
    }
}

/**
 * One lazy person row per blocked user, drawn like every other people list: their picture, name and short key, with
 * Unblock on the right. Holding a row explains what unblocking does.
 */
private fun LazyListScope.blockedUsersItems(
    appState: WhiteNoiseAppState,
    users: List<BlockedUserFfi>,
    busyUser: String?,
    onUnblock: (BlockedUserFfi) -> Unit,
) {
    itemsIndexed(users, key = { _, user -> "blocked_users.${user.publicKey}" }) { index, user ->
        val unblockExplanation = stringResource(R.string.explanation_privacy_blocked_unblock)
        val unblockLabel = stringResource(R.string.profile_unblock)
        val title = appState.chatMemberTitle(user.publicKey)
        Box(
            modifier =
                Modifier
                    .padding(top = if (index == 0) WhiteNoiseSpacing.Related else 0.dp)
                    .then(if (index == 0) Modifier.testTag("blocked_users.group") else Modifier),
        ) {
            PersonRow(
                title = title,
                subtitle = appState.shortNpub(user.publicKey).takeIf { it.isNotBlank() && it != title },
                avatarSeed = user.publicKey,
                avatarUrl = appState.privateContactAvatarSource(user.publicKey),
                avatarDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteAvatarFetch = false,
                index = index,
                count = users.size,
                modifier =
                    Modifier
                        .explainOnLongPress(Explanation(title, unblockExplanation))
                        .testTag("blocked_users.row.${user.publicKey}"),
                trailing = {
                    TextButton(
                        onClick = { onUnblock(user) },
                        enabled = busyUser == null,
                        modifier =
                            Modifier
                                .testTag("blocked_users.unblock.${user.publicKey}")
                                .semantics { contentDescription = "$unblockLabel, $title" },
                    ) { Text(unblockLabel) }
                },
            )
        }
    }
}

/** The toast for an unconfirmed outcome; a confirmed change needs none because the list itself updates. */
internal fun blockOutcomeMessage(outcome: BlockOutcome): Int? =
    when (outcome) {
        BlockOutcome.Confirmed -> null
        BlockOutcome.Uncertain -> R.string.block_publication_uncertain
        BlockOutcome.Unavailable -> R.string.block_list_unavailable
        BlockOutcome.TooLarge -> R.string.error_update_too_large
        BlockOutcome.Failed -> R.string.block_change_failed
    }
