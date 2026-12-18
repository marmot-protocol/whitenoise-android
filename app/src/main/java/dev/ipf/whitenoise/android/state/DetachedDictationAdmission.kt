package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest

/** Checks the captured target before a new admission. Retries first recover any existing ownership. */
internal suspend fun MarmotInterface.admitDetachedDictationText(
    request: ConversationDictationSendRequest,
    text: String,
    clientToken: String,
    probeExistingAdmission: Boolean,
    targetStillCurrent: suspend () -> Boolean,
): SendSummaryFfi? {
    if (probeExistingAdmission) {
        recoveredLocalSend(request.accountRef, request.groupIdHex, clientToken)?.let { return it }
    }
    val replyTarget = request.replyToMessageIdHex?.takeIf(String::isNotBlank)
    val canAdmit =
        probeExistingAdmission ||
            selectedDraftOrNull(request.accountRef, request.groupIdHex)?.let { selected ->
                val storedReply = selected.draft?.replyToMessageIdHex?.takeIf(String::isNotBlank)
                val replyOk = storedReply == null || storedReply.equals(replyTarget, ignoreCase = true)
                selected.draft?.mediaAttachments.isNullOrEmpty() && replyOk
            } == true
    if (!canAdmit || !targetStillCurrent()) return null
    return sendComposerTextWithToken(
        account = request.accountRef,
        group = request.groupIdHex,
        replyTarget = replyTarget,
        text = text,
        token = clientToken,
        probeExistingAdmission = false,
    )
}
