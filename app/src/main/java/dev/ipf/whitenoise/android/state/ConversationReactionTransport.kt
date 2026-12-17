package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.core.Nip30Emoji
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Publishes an add and reports native acceptance before releasing the upload tracker. */
internal suspend fun ConversationController.commitReactionAdd(
    owner: ReactionMutationTarget,
    emoji: String,
    onCommitted: () -> Unit,
) {
    val account = owner.account
    val target = owner.messageId
    val ensureCurrent = {
        owner.requireAvailable()
        if (appState.activeAccountRef != account ||
            appState.runtimeGeneration != conversationRuntimeGeneration ||
            appState.mediaUploadSessionEpoch() != mediaUploadSessionEpoch
        ) {
            throw CancellationException("reaction artwork owner changed")
        }
    }
    ensureCurrent()
    val artwork =
        if (Nip30Emoji.shortcodesIn(emoji).singleOrNull() == emoji) {
            emojiArtworkForSend(account, emoji)
        } else {
            emptyList()
        }
    ensureCurrent()
    val uploadKey = "reaction:$target:$emoji"
    val uploadJob =
        if (artwork.isEmpty()) null else appState.trackInFlightMediaUpload(account, group.groupIdHex, uploadKey)
    try {
        val controllerContext = currentCoroutineContext()
        val publishLock: EmojiPublishLock = { publish ->
            withContext(controllerContext) {
                appState.withGroupCommitLock(account, group.groupIdHex) {
                    ensureCurrent()
                    appState.untrackInFlightMediaUpload(account, group.groupIdHex, uploadKey, uploadJob)
                    appState.marmotIo(MarmotTraceSection.MESSAGE_REACT) { publish() }
                }
            }
        }
        if (artwork.isEmpty()) {
            publishLock { appState.marmot().reactToMessage(account, group.groupIdHex, target, emoji) }
        } else {
            appState.marmotIo(MarmotTraceSection.MESSAGE_REACT) {
                sendReactionWithCustomEmoji(
                    account,
                    group.groupIdHex,
                    target,
                    emoji,
                    artwork,
                    appState.emojiUploads,
                    ensureCurrent = { withContext(controllerContext) { ensureCurrent() } },
                    publishLock = publishLock,
                    uploadArtwork = { missing ->
                        appState.marmotTransfer(MarmotTraceSection.MEDIA_UPLOAD) {
                            uploadEmojiArtwork(account, group.groupIdHex, missing)
                        }
                    },
                )
            }
        }
        onCommitted()
    } finally {
        appState.untrackInFlightMediaUpload(account, group.groupIdHex, uploadKey, uploadJob)
    }
}

/** Retracts every matching own event, including duplicates from linked devices, in one native mutation. */
internal suspend fun ConversationController.commitReactionRemoval(
    owner: ReactionMutationTarget,
    emoji: String,
    onCommitted: () -> Unit,
) {
    val target = owner.messageId
    appState.withGroupCommitLock(owner.account, group.groupIdHex) {
        owner.requireAvailable()
        try {
            appState.marmotIo { unreactFromMessageMatching(owner.account, group.groupIdHex, target, emoji) }
        } catch (absent: MarmotKitException.ReactionNotFound) {
            // A sibling may have removed it already. Confirm absence on this device before settling the tap.
            if (readOwnReaction(target, emoji)) throw absent
        }
        onCommitted()
    }
}

/** Reads the complete local reaction set for one message while it belongs to this conversation. */
internal suspend fun <T> ConversationController.readReactionRecords(
    target: String,
    project: (List<TimelineUserReactionFfi>) -> T,
): T {
    val account = requireNotNull(conversationAccountRef)
    check(acceptsConversationActionOwner(account, group.groupIdHex))
    val rows = appState.marmotIo { project(messageReactions(account, group.groupIdHex, target)) }
    check(acceptsConversationActionOwner(account, group.groupIdHex))
    return rows
}

/** Checks effective local ownership; reaction detail event IDs only represent a sender/emoji pair. */
internal suspend fun ConversationController.readOwnReaction(
    target: String,
    emoji: String,
): Boolean {
    val me = requireNotNull(conversationAccountIdHex)
    return readReactionRecords(target) { rows ->
        rows.any { it.emoji == emoji && it.sender.equals(me, ignoreCase = true) }
    }
}

/** Advances the read marker after any accepted add without coupling it to reaction rollback. */
internal suspend fun ConversationController.markReactionTargetRead(target: String) {
    runCatchingCancellable { markReadUpTo(target) }
        .onFailure {
            if (BuildConfig.DEBUG) Log.w("DMConversation", "mark-read after reaction failed", it)
        }
}
