package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.agent.prependAgentMention

/** Checks the captured target before a new admission. Retries first recover any existing ownership. */
internal suspend fun MarmotInterface.admitDetachedDictationText(
    request: ConversationDictationSendRequest,
    text: String,
    clientToken: String,
    probeExistingAdmission: Boolean,
    targetStillCurrent: suspend () -> Boolean,
): SendSummaryFfi? {
    val recovered =
        if (probeExistingAdmission) recoveredLocalSend(request.accountRef, request.groupIdHex, clientToken) else null
    if (recovered != null) return recovered
    val replyTarget = request.replyToMessageIdHex?.takeIf(String::isNotBlank)
    val canAdmit =
        probeExistingAdmission ||
            selectedDraftOrNull(request.accountRef, request.groupIdHex)?.let { selected ->
                val storedReply = selected.draft?.replyToMessageIdHex?.takeIf(String::isNotBlank)
                val replyOk = storedReply == null || storedReply.equals(replyTarget, ignoreCase = true)
                selected.draft?.mediaAttachments.isNullOrEmpty() && replyOk
            } == true
    return if (canAdmit && targetStillCurrent()) {
        sendComposerTextWithToken(
            account = request.accountRef,
            group = request.groupIdHex,
            replyTarget = replyTarget,
            text = text,
            token = clientToken,
            probeExistingAdmission = false,
        )
    } else {
        null
    }
}

/** Applies the captured default to detached dictation if the native group has no explicitly addressed agent. */
@Suppress("ReturnCount") // Direct chats, blocked targets and missing evidence keep distinct outcomes.
internal suspend fun WhiteNoiseAppState.addressDetachedDictationForAgent(
    request: ConversationDictationSendRequest,
    storedHex: String?,
    replyTarget: String?,
): String? {
    val accountRef = request.accountRef
    val text = request.payload
    val viewerHex = accounts.firstOrNull { it.label == accountRef }?.accountIdHex
    if (storedHex == null || storedHex.equals(viewerHex, ignoreCase = true) || text.isBlank()) return text
    val blocks = runtimeMirrors.blocks
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex)) return text
    val needsDefault =
        runCatchingCancellable {
            needsDetachedAgentMention(accountRef, request.groupIdHex, text, storedHex, replyTarget)
        }.getOrNull()
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex) || needsDefault == false) return text
    if (needsDefault == null) return null
    val npub = profiles.cachedNpub(storedHex) ?: resolveNpubForDisplay(storedHex)
    if (blocks.isBlockedOrUnresolved(accountRef, storedHex)) return text
    return npub.takeIf(String::isNotBlank)?.let { prependAgentMention(text, it) }
}

/** Null means the required chat or membership data was unavailable. */
internal fun isDetachedGroupMemberTarget(
    targetHex: String,
    rowPresent: Boolean,
    isDirect: Boolean,
    members: List<AppGroupMemberRecordFfi>,
): Boolean? =
    if (!rowPresent || members.isEmpty()) {
        null
    } else {
        isGroupMemberTarget(targetHex, isDirect = isDirect, membersLoaded = true, members = members)
    }

/** Reads the native roster and explicit addressing since a detached draft has no mounted controller. */
private suspend fun WhiteNoiseAppState.needsDetachedAgentMention(
    accountRef: String,
    groupIdHex: String,
    text: String,
    storedHex: String,
    replyTarget: String?,
): Boolean? =
    marmotIo {
        val row = chatListRow(accountRef, groupIdHex)
        val members = groupMembers(accountRef, groupIdHex)
        val isDirect = row != null && GroupProjector.isDm(row.conversationKind, members.size, row.groupName)
        val validMember = isDetachedGroupMemberTarget(storedHex, row != null, isDirect, members) ?: return@marmotIo null
        if (!validMember) return@marmotIo false
        val mentionedAgent =
            agentPromptMentions(text.trim()).any { isExplicitAgentRecipient(accountRef, storedHex, members, it) }
        if (mentionedAgent) return@marmotIo false
        val reply = replyTarget?.let { agentPromptReplySender(accountRef, groupIdHex, it) }
        reply == null || !isExplicitAgentRecipient(accountRef, storedHex, members, reply)
    }

/** Releases the dispatch claim if transport has not accepted this send. */
internal fun ConversationDictationSendRequest.rejectDetachedSend(): Boolean {
    onDispatchRejectedBeforeTransport()
    return false
}

/** Rechecks both the saved setting and resolved address across the final roster read. */
internal suspend fun detachedAgentAddressIsCurrent(
    target: String?,
    targetStillCurrent: () -> Boolean,
    resolveAddress: suspend () -> String?,
    addressed: String,
): Boolean = targetStillCurrent() && (target == null || (resolveAddress() == addressed && targetStillCurrent()))
