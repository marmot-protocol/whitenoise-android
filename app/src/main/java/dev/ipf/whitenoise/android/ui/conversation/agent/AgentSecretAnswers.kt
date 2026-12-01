package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * True only in a chat of exactly the viewer and [agentPubkeyHex]: a secret answer is accepted in a two-person chat,
 * and the agent that asked must be one of the two (D-041, D-181). A removed agent leaves two people and no agent. An
 * unverified roster never qualifies.
 */
internal fun secretAnswersAllowed(
    membersVerified: Boolean,
    members: List<AppGroupMemberRecordFfi>,
    agentPubkeyHex: String,
): Boolean =
    membersVerified &&
        GroupProjector.uniqueMemberCount(members) == 2 &&
        members.any { member ->
            GroupProjector.memberRef(member).equals(agentPubkeyHex, ignoreCase = true) ||
                member.memberIdHex.equals(agentPubkeyHex, ignoreCase = true)
        }

/** [secretAnswersAllowed] for [agentPubkeyHex] in this chat, read from the verified live roster. */
internal fun ConversationController.allowsSecretAnswerTo(agentPubkeyHex: String): Boolean =
    secretAnswersAllowed(
        membersVerified = membersVerified,
        members = members,
        agentPubkeyHex = agentPubkeyHex,
    )

/** [secretAnswersAllowed] for [item] in [controller]'s chat. */
internal fun secretAnswersFor(
    controller: ConversationController,
    item: AgentItem,
): Boolean = controller.allowsSecretAnswerTo(item.agentPubkeyHex)

/**
 * [send] for [item]'s answers, returning whether the answer started; `onAdmitted` then reports MDK's admission. An
 * answer to a secret question goes only while [rosterAllows] still accepts the asking agent, read from the cached
 * roster as the answer leaves. That narrows the window after the card drew but does not close it: a member change
 * still in flight can land first, and only a member-restricted send in MDK closes it. A refused answer sends nothing
 * and returns false, so the card keeps it and says why.
 */
internal fun secretCheckedSend(
    item: AgentItem,
    rosterAllows: (agentPubkeyHex: String) -> Boolean,
    send: (AgentRequest, onAdmitted: (Boolean) -> Unit) -> Unit,
): SecretAnswerSend =
    { request, onAdmitted ->
        val secret = (request as? AgentRequest.Questions)?.secret == true
        val allowed = !secret || rosterAllows(item.agentPubkeyHex)
        if (allowed) send(request, onAdmitted)
        allowed
    }

/** [secretCheckedSend] for [item] in [controller]'s chat, remembered so the row's actions stay equal. */
@Composable
internal fun rememberSecretCheckedSend(
    controller: ConversationController,
    item: AgentItem,
    requests: AgentRequestSender,
): SecretAnswerSend =
    remember(controller, item, requests) {
        secretCheckedSend(item, controller::allowsSecretAnswerTo, requests::send)
    }
