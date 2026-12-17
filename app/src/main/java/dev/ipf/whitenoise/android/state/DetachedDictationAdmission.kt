package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest

/** Admits only a matching text-only draft on the first attempt. Retries probe their existing token. */
internal suspend fun MarmotInterface.admitDetachedDictationText(
    request: ConversationDictationSendRequest,
    replyTarget: String?,
    text: String,
    clientToken: String,
    probeExistingAdmission: Boolean,
): SendSummaryFfi? {
    val canAdmit =
        probeExistingAdmission ||
            selectedDraftOrNull(request.accountRef, request.groupIdHex)?.let { selected ->
                val storedReply = selected.draft?.replyToMessageIdHex?.takeIf(String::isNotBlank)
                val replyOk = storedReply == null || storedReply.equals(replyTarget, ignoreCase = true)
                selected.draft?.mediaAttachments.isNullOrEmpty() && replyOk
            } == true
    if (!canAdmit) return null
    return sendComposerTextWithToken(
        account = request.accountRef,
        group = request.groupIdHex,
        replyTarget = replyTarget,
        text = text,
        token = clientToken,
        probeExistingAdmission = probeExistingAdmission,
    )
}
