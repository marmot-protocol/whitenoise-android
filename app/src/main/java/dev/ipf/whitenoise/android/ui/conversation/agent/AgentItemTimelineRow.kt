@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hidesTranscriptSenderAvatars
import dev.ipf.whitenoise.android.state.remotePictureBlockedFor
import dev.ipf.whitenoise.android.state.usesDirectTranscriptChrome
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentIdentityBadge
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.showsAgentBadge
import dev.ipf.whitenoise.android.ui.conversation.LocalTailAvatarMotion
import dev.ipf.whitenoise.android.ui.conversation.messages.conversationSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * One agent item in the transcript, at the latest version MDK holds.
 *
 * Items sit in the agent's column beside its message bubbles: indented past the avatar gutter in
 * group chats, flush in direct chats. The agent's words stay ordinary bubbles; this row draws what
 * the agent did and what it asks. The timeline calls this only for items that need attention.
 */
@Composable
internal fun AgentItemTimelineRow(
    agentItem: AgentItem,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    context: AgentItemRowContext,
) {
    val account = controller.conversationAccountRef
    val agentName = appState.displayNameForAccount(account, agentItem.agentPubkeyHex)
    val actions = rememberTimelineActions(agentItem, agentName, controller, appState, context)
    if (agentItemLayout(agentItem) == AgentItemLayout.Session) {
        AgentItemContent(agentItem, actions)
        return
    }
    val groupChrome =
        GroupProjector.shouldShowTranscriptSenderAvatar(isDm = controller.usesDirectTranscriptChrome, mine = false)
    val showAvatarGutter = groupChrome && !controller.hidesTranscriptSenderAvatars(appState)
    Box(Modifier.fillMaxWidth()) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(start = if (showAvatarGutter) AgentAvatarGutter else 0.dp, end = AgentTrailingGutter),
            verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs),
        ) {
            if (groupChrome && context.showSenderName) {
                AgentItemSenderHeader(agentName, agentItem.agentPubkeyHex)
            }
            AgentItemContent(
                agentItem,
                actions,
                Modifier.widthIn(max = AgentContentMaxWidth),
                startedByName = startedByName(agentItem, controller, appState),
            )
            context.answeredBy?.let { name ->
                Text(
                    text = stringResource(R.string.agent_answered_by, name),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            context.threadTaskId?.let { AgentThreadLink(it) }
        }
        if (showAvatarGutter && context.showSenderAvatar) {
            Box(Modifier.align(Alignment.BottomStart).then(LocalTailAvatarMotion.current)) {
                AgentRowAvatar(agentItem, agentName, appState, controller)
            }
        }
    }
}

/** Sender line above a group agent item; adds the compact badge when the sender is a known agent. */
@Composable
internal fun AgentItemSenderHeader(
    agentName: String,
    agentPubkeyHex: String,
) {
    val modifier = Modifier.padding(start = Dimens.spaceXs, bottom = Dimens.spaceXxs)
    if (!showsAgentBadge(agentPubkeyHex)) {
        EmojiLabel(
            text = agentName,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
    } else {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
        ) {
            EmojiLabel(
                text = agentName,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f, fill = false),
            )
            AgentIdentityBadge(agentPubkeyHex, compact = true)
        }
    }
}

/** What the row offers: its requests, the secret-answer gate and, on a waiting approval, whom it waits for. */
@Composable
private fun rememberTimelineActions(
    agentItem: AgentItem,
    agentName: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    context: AgentItemRowContext,
): AgentItemActions {
    val requests = rememberAgentRequestSender(agentItem, controller, appState)
    val senderBlocked =
        appState.runtimeMirrors.blocks.isBlockedOrUnresolved(
            controller.conversationAccountRef,
            agentItem.agentPubkeyHex,
        )
    return AgentItemActions(
        agentName = agentName,
        enabled =
            !context.readOnly &&
                !senderBlocked &&
                !controller.agentTimeline.sessionReads.mayHideRunningSession(agentItem),
        rowId = agentItem.rowId,
        status = requests.status,
        noResponse = requests.noResponse,
        onSend = requests::send,
        sessionControls = context.sessionControls,
        approvalHolders =
            rememberApprovalHolderKeys(agentItem, controller)?.map {
                appState.displayNameForAccount(controller.conversationAccountRef, it)
            },
        secretAnswers = secretAnswersFor(controller, agentItem),
        onSendSecret = rememberSecretCheckedSend(controller, agentItem, requests),
        viewerPubkeyHex = controller.conversationAccountIdHex,
        questionDraft = rememberQuestionDraft(agentItem, controller),
    ).withDraftContext(controller, agentItem.agentPubkeyHex)
}

/** Draws an agent’s conversation-owned picture using the sender’s fetch policy. */
@Composable
private fun AgentRowAvatar(
    agentItem: AgentItem,
    agentName: String,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
) {
    val hex = agentItem.agentPubkeyHex
    val allowRemoteFetch = !controller.remotePictureBlockedFor(hex)
    val picture = rememberAgentAvatarPicture(hex, controller, appState, AgentRowAvatarSize)
    Avatar(
        title = agentName,
        seed = hex,
        size = AgentRowAvatarSize,
        pictureUrl = conversationSenderAvatarUrl(hex, controller, appState),
        picture = picture,
        pictureDomain = MediaTrustDomain.publicProfiles(controller.boundAccountRef),
        allowRemoteFetch = allowRemoteFetch,
    )
}

/** Names the member whose chat message started a turn, or null when the turn names none or it is not loaded. */
private fun startedByName(
    item: AgentItem,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): String? =
    item.startedByMessageId
        ?.takeIf { item.body is AgentItemBody.Turn }
        ?.let { controller.retainedTimelineItem(it)?.record?.sender }
        ?.let { appState.displayNameForAccount(controller.conversationAccountRef, it) }

/** Draws [item] in the layout its type and state call for. Shared by the transcript and previews. */
@Composable
internal fun AgentItemContent(
    item: AgentItem,
    actions: AgentItemActions,
    modifier: Modifier = Modifier,
    startedByName: String? = null,
) {
    if (item.firstEventMissing) {
        Text(
            text = stringResource(R.string.agent_activity_earlier),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(horizontal = Dimens.spaceXs),
        )
    }
    when (agentItemLayout(item)) {
        AgentItemLayout.Turn -> AgentTurnLine(item, actions, modifier, startedByName)
        AgentItemLayout.Session -> AgentSessionContent(item, actions, modifier)
        AgentItemLayout.ApprovalCard -> AgentApprovalCard(item, actions, modifier)
        AgentItemLayout.QuestionCard -> AgentQuestionCard(item, actions, modifier)
        AgentItemLayout.Activity -> AgentActivityLine(item, modifier, actions)
    }
}

/** 30 dp avatar slot plus its 6 dp gap, matching incoming bubbles in group chats. */
private val AgentAvatarGutter = 36.dp
private val AgentTrailingGutter = 24.dp
private val AgentContentMaxWidth = 560.dp
private val AgentRowAvatarSize = 30.dp
