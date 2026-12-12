package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.AgentAccountBadge
import dev.ipf.whitenoise.android.ui.common.OfficialVerifiedBadge
import dev.ipf.whitenoise.android.ui.common.isKnownAgentAccount

/** True when a group conversation's current roster contains at least one non-self known AI agent. */
internal fun conversationHasKnownAgentMember(
    isDm: Boolean,
    members: List<AppGroupMemberRecordFfi>,
    selfAccountIdHex: String?,
    knownAgents: KnownAgentAccounts,
): Boolean {
    if (isDm) return false
    return members.any { member ->
        !member.memberIdHex.equals(selfAccountIdHex, ignoreCase = true) &&
            knownAgents.contains(member.memberIdHex)
    }
}

/**
 * Conversation header title line; appends compact official verified and AI agent badges for 1:1 chats.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationHeaderTitleRow(
    title: String,
    dmPeerAccountIdHex: String?,
) {
    val official = OfficialAccounts.isOfficialAccount(dmPeerAccountIdHex)
    val isAgentDm = isKnownAgentAccount(dmPeerAccountIdHex)
    if (!official && !isAgentDm) {
        EmojiLabel(
            title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("conversation.header.name").directHitTarget(),
        )
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            EmojiLabel(
                title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).testTag("conversation.header.name").directHitTarget(),
            )
            if (official) OfficialVerifiedBadge(compact = true)
            if (isAgentDm) AgentAccountBadge(compact = true)
        }
    }
}

/**
 * Conversation header subtitle line: member count, compact non-interactive agent indicator when a group's
 * roster includes a known AI agent, and optional disappearing-messages timer badge.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ConversationHeaderSubtitleRow(
    membersSubtitle: String?,
    hasAgentMembers: Boolean,
    showTimer: Boolean,
    labelStyle: TextStyle,
    labelColor: Color,
    timerBadge: @Composable () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // The timer and agent indicator keep their width; a long member line yields first.
        if (membersSubtitle != null) {
            Text(
                membersSubtitle,
                style = labelStyle,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (hasAgentMembers) {
            AgentAccountBadge(compact = true)
        }
        if (showTimer) {
            if (membersSubtitle != null || hasAgentMembers) {
                Text("·", style = labelStyle, color = labelColor)
            }
            timerBadge()
        }
    }
}
