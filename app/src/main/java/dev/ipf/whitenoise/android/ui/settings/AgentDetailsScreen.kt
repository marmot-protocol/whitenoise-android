package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.AgentReads
import dev.ipf.whitenoise.android.state.AgentStanding
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentAccountProfileAsync
import dev.ipf.whitenoise.android.state.rememberKnownAgent
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission
import dev.ipf.whitenoise.android.ui.common.MyAgentMarkSwitch
import dev.ipf.whitenoise.android.ui.common.WithKnownAgent
import dev.ipf.whitenoise.android.ui.common.WithPicturePermission
import dev.ipf.whitenoise.android.ui.common.isMyAgent
import dev.ipf.whitenoise.android.ui.common.mayRequest
import dev.ipf.whitenoise.android.ui.common.rememberChatListGroupAvatar
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.common.rememberPicturesOfPeopleIn
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** One agent for the account that was active when the page opened; another account closes it. */
@Composable
internal fun AgentDetailsRoute(
    appState: WhiteNoiseAppState,
    agentIdHex: String?,
    onOpenChat: (ChatListItem) -> Unit,
    onBack: () -> Unit,
) {
    val accountRef = appState.activeAccountRef
    val openedFor = remember { accountRef }
    if (agentIdHex == null || accountRef == null || accountRef != openedFor) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val directory = rememberAgentDirectory(appState, agentIdHex = agentIdHex)
    val agent = directory.agents?.firstOrNull { it.accountIdHex == agentIdHex }
    val chats = agent?.chats.orEmpty()
    val reads = rememberAgentReads(appState)
    val rightsFailed = reads != null && chats.any { reads.standingFailed(agentIdHex, it.group.groupIdHex) }
    RepeatedAgentRead(listOf(reads, agent?.directChatIds, reads?.attempt)) {
        if (agent != null) reads?.readOffline(agent)
    }
    val title = appState.chatMemberTitle(agentIdHex)
    val scope = rememberCoroutineScope()
    WithPicturePermission(rememberPicturesOfPeopleIn(appState, chats)) {
        AgentDetailsContent(
            agentIdHex = agentIdHex,
            chats = chats,
            onBack = onBack,
            onRetry =
                {
                    directory.retry?.invoke()
                    scope.launch { reads?.retryFailed() }
                    Unit
                }.takeIf { directory.retry != null || rightsFailed },
            identity = {
                AgentIdentityRow(
                    agentIdHex = agentIdHex,
                    title = title,
                    shortKey = appState.shortNpub(agentIdHex).takeIf { it.isNotBlank() && it != title },
                    offline = agent != null && reads?.isOffline(agent) == true,
                    pictureUrl = appState.contactAvatarSource(agentIdHex),
                    onClick = {
                        // The badges may have forgotten this agent, and its profile only knows theirs.
                        appState.rememberKnownAgent(accountRef, agentIdHex)
                        appState.presentAccountProfileAsync(agentIdHex)
                    },
                    trusted = isMyAgent(agentIdHex) || agent?.trusted == true,
                )
            },
        ) { chat, index ->
            AgentChat(appState, reads, agentIdHex, chat, index, chats.size) { onOpenChat(chat) }
        }
    }
}

/** The agent, the user's mark, and the chats both are in, with [onRetry] while a read about them has failed. */
@Composable
internal fun AgentDetailsContent(
    agentIdHex: String,
    chats: List<ChatListItem>,
    onBack: () -> Unit,
    onRetry: (() -> Unit)? = null,
    identity: @Composable () -> Unit,
    chatRow: @Composable (ChatListItem, Int) -> Unit,
) {
    BackHandler(onBack = onBack)
    SettingsScaffold(title = stringResource(R.string.agent_account_badge_label), onBack = onBack) {
        SettingsList(listTag = "agent_details.list", verticalArrangement = Arrangement.Top) {
            item(key = "identity") { identity() }
            item(key = "mark") {
                MyAgentMarkSwitch(agentIdHex, Modifier.padding(top = WhiteNoiseSpacing.FormField))
            }
            if (chats.isNotEmpty() || onRetry != null) {
                item(key = "chats") {
                    Box(Modifier.padding(top = WhiteNoiseSpacing.FormField, bottom = WhiteNoiseSpacing.Related)) {
                        SettingsSection(stringResource(R.string.chats))
                    }
                }
                itemsIndexed(chats, key = { _, chat -> chat.group.groupIdHex }) { index, chat -> chatRow(chat, index) }
                if (onRetry != null) item(key = "retry") { AgentsRetryButton(onRetry) }
            }
        }
    }
}

/** Who the agent is. Its profile opens from here. */
@Composable
internal fun AgentIdentityRow(
    agentIdHex: String,
    title: String,
    shortKey: String?,
    offline: Boolean,
    pictureUrl: String?,
    onClick: () -> Unit,
    trusted: Boolean = isMyAgent(agentIdHex),
) {
    WithKnownAgent(agentIdHex) {
        PersonRow(
            title = title,
            subtitle = if (offline) stringResource(R.string.agent_offline) else shortKey,
            avatarSeed = agentIdHex,
            avatarUrl = pictureUrl,
            avatarDomain = AvatarImageLoader.publicProfiles(),
            allowRemoteAvatarFetch = LocalPicturePermission.current?.mayRequest(agentIdHex) != false,
            officialAccount = agentIdHex,
            agentAccount = agentIdHex,
            onClick = onClick,
            secondaryContent = agentLookalikeWarning(agentIdHex, trusted),
            modifier = Modifier.testTag("agent_details.identity"),
        )
    }
}

/** One shared chat with what the user may do there. Tapping it opens the chat. */
@Composable
private fun AgentChat(
    appState: WhiteNoiseAppState,
    reads: AgentReads?,
    agentIdHex: String,
    chat: ChatListItem,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val group = chat.group.groupIdHex
    LaunchedEffect(reads, agentIdHex, group) { reads?.readStanding(agentIdHex, group) }
    val avatar = rememberChatListGroupAvatar(appState, chat)
    // The chat's own permission withholds its picture once the user has left it.
    WithPicturePermission(avatar.permission) {
        PersonRow(
            title = chatListItemDisplayTitle(chat, appState, rememberGroupTitleCopy()),
            subtitle = null,
            avatarSeed = chat.avatarColorSeed,
            avatarUrl = avatar.pictureUrl,
            avatarImage = avatar.image,
            avatarDomain = avatar.pictureDomain,
            groupAnimation = avatar.groupAnimation,
            index = index,
            count = count,
            onClick = onClick,
            secondaryContent = agentSecondLine(reads?.let { agentChatLine(it, agentIdHex, group) }),
            modifier = Modifier.testTag("agent_details.chat.$group"),
        )
    }
}

/** What is known about one chat: its standing, that reading it failed, or nothing yet. */
@Composable
private fun agentChatLine(
    reads: AgentReads,
    agentIdHex: String,
    groupIdHex: String,
): String? {
    val standing = reads.standing(agentIdHex, groupIdHex)
    return when {
        standing != null -> agentStandingLabel(standing)
        reads.standingFailed(agentIdHex, groupIdHex) -> stringResource(R.string.media_unavailable_short)
        else -> null
    }
}

/** What the user may do with an agent in one chat, in the agent's own terms. */
@Composable
internal fun agentStandingLabel(standing: AgentStanding): String =
    stringResource(
        when (standing) {
            AgentStanding.AskAndApprove -> R.string.agent_standing_ask_and_approve
            AgentStanding.Ask -> R.string.agent_standing_ask
            AgentStanding.Approve -> R.string.agent_standing_approve
            AgentStanding.ViewOnly -> R.string.agent_view_only
            AgentStanding.NotReported -> R.string.agent_standing_not_reported
            AgentStanding.Unsettled -> R.string.media_unavailable_short
        },
    )
