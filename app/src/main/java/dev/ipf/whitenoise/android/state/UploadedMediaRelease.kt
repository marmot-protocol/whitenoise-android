package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import kotlinx.coroutines.CancellationException

/**
 * Gives MDK back the staging of uploaded [references] this host will not admit, such as a composer send cancelled or
 * discarded after its upload returned, or one MDK refused for good. MDK keeps each upload staged for seven days until
 * a message admits it, and an account holding 256 of them can upload no more media until they expire (#4900). The call
 * runs off Main and is best effort: rows it fails to release still expire. It runs for a signed-out account too, whose
 * database and staging MDK keeps for a later sign-in, and MDK refuses it only for an account that no longer exists. MDK
 * keeps any reference a pending or sent message already owns, so a late call is safe.
 */
@Suppress("TooGenericExceptionCaught") // Best effort: an unreleased row expires on its own.
internal fun WhiteNoiseAppState.abandonUploadedMedia(
    account: String,
    groupIdHex: String,
    references: List<MediaAttachmentReferenceFfi>,
) {
    if (references.isEmpty()) return
    launchMutation {
        try {
            marmotIo { abandonUploadedMedia(account, groupIdHex, references) }
            appStateDebug { "gave back the staging of ${references.size} uploaded attachment(s)" }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            appStateDebug(failure) { "uploaded media staging release failed" }
        }
    }
}

/**
 * How a composer send in this chat gives back the staging of uploads it will not admit, for [account]. The retained
 * send keeps this after the conversation screen is gone, so it holds only the app state and the ids, never the
 * controller and its loaded timeline.
 */
internal fun ConversationController.uploadedMediaRelease(account: String): (List<MediaAttachmentReferenceFfi>) -> Unit {
    val state = appState
    val groupIdHex = group.groupIdHex
    return { references -> state.abandonUploadedMedia(account, groupIdHex, references) }
}
