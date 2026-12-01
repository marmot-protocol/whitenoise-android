package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * True only in a chat of exactly the viewer and [agentPubkeyHex]: a secret answer is accepted in a two-person chat,
 * and the agent that asked must be one of the two (D-041, D-181). A removed agent leaves two people and no agent.
 */
internal fun secretAnswersAllowed(
    membersLoaded: Boolean,
    members: List<AppGroupMemberRecordFfi>,
    agentPubkeyHex: String,
): Boolean =
    membersLoaded &&
        GroupProjector.uniqueMemberCount(members) == 2 &&
        members.any { member ->
            GroupProjector.memberRef(member).equals(agentPubkeyHex, ignoreCase = true) ||
                member.memberIdHex.equals(agentPubkeyHex, ignoreCase = true)
        }

/** [secretAnswersAllowed] for [item] in [controller]'s chat, read from the live roster. */
internal fun secretAnswersFor(
    controller: ConversationController,
    item: AgentItem,
): Boolean = secretAnswersAllowed(controller.membersLoaded, controller.members, item.agentPubkeyHex)

/**
 * [send], except that an answer to a secret question goes out only while the roster still qualifies. It is read as the
 * answer leaves, so a member change after the card drew cannot send it to a chat that no longer does.
 */
internal fun secretCheckedSend(
    controller: ConversationController,
    item: AgentItem,
    send: (AgentRequest) -> Unit,
): (AgentRequest) -> Unit =
    { request ->
        val secret = (item.body as? AgentItemBody.Question)?.questions.orEmpty().any { it.secret }
        if (!secret || secretAnswersFor(controller, item)) send(request)
    }
