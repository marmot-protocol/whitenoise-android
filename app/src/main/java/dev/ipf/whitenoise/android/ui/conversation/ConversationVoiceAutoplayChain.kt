package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentsFor
import dev.ipf.whitenoise.android.state.cachedHiddenMessageIdsInGroup
import dev.ipf.whitenoise.android.state.isMessageDeleted
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.voicePlaybackSource
import dev.ipf.whitenoise.android.ui.conversation.media.materializeVoiceAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Continues playback when the next visible message in this chat contains a voice note. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
internal fun ConversationVoiceAutoplayChainEffect(
    controller: ConversationController,
    chatId: String,
    appState: WhiteNoiseAppState,
    groupTitleCopy: GroupTitleCopy,
    scope: CoroutineScope,
) {
    val context = LocalContext.current
    DisposableEffect(controller, chatId) {
        val ownerKey = controller.group.groupIdHex
        var pendingAutoplayJob: Job? = null
        val unregister =
            dev.ipf.whitenoise.android.audio.VoicePlaybackController.registerCompletionCallback(
                ownerKey,
            ) { completedKey ->
                val nextMsg = nextVoiceAutoplayRow(controller, completedKey) ?: return@registerCompletionCallback
                val audioEntry =
                    controller.attachmentsFor(nextMsg).firstOrNull { (_, r) ->
                        r.mediaType.startsWith("audio/", ignoreCase = true)
                    } ?: return@registerCompletionCallback
                val idx = audioEntry.index
                val ref = audioEntry.value
                val expectedGeneration =
                    dev.ipf.whitenoise.android.audio.VoicePlaybackController
                        .currentPlaybackGeneration()
                pendingAutoplayJob?.cancel()
                pendingAutoplayJob =
                    scope.launch {
                        val mine = controller.isMessageMine(nextMsg.record)
                        val file =
                            runCatchingCancellable {
                                materializeVoiceAttachment(
                                    context = context,
                                    controller = controller,
                                    messageIdHex = nextMsg.record.messageIdHex,
                                    attachmentIndex = idx,
                                    reference = ref,
                                    mine = mine,
                                    allowWhileBackgrounded = true,
                                )
                            }.getOrNull() ?: return@launch
                        val source =
                            controller
                                .takeUnless { it.isVoiceAutoplayRetracted(nextMsg.record.messageIdHex) }
                                ?.voicePlaybackSource(appState, nextMsg.record.messageIdHex, groupTitleCopy)
                                ?: run {
                                    EphemeralPlaybackStore.retireIfTracked(file)
                                    return@launch
                                }
                        dev.ipf.whitenoise.android.audio.VoicePlaybackController
                            .play(
                                voicePlaybackKey(nextMsg.record.messageIdHex, idx, ref.sourceEpoch),
                                file,
                                ownerKey = ownerKey,
                                source = source,
                                expectedGeneration = expectedGeneration,
                            )
                    }
            }
        onDispose {
            pendingAutoplayJob?.cancel()
            unregister()
        }
    }
}

/**
 * Whether [messageId] was hidden, deleted or expired while its voice note was still loading. This asks about the id
 * because a row can also leave the loaded window through paging, which must not stop autoplay.
 */
private fun ConversationController.isVoiceAutoplayRetracted(messageId: String): Boolean =
    messageId in batchDeletePresentation.pendingLocalHideIds.value ||
        messageId in appState.cachedHiddenMessageIdsInGroup(conversationAccountRef, group.groupIdHex) ||
        isMessageDeleted(messageId) ||
        isRetainedRowGone(messageId)

/** Reads the current timeline at completion and stops if the completed row has left the window. */
private fun nextVoiceAutoplayRow(
    controller: ConversationController,
    completedKey: String,
): TimelineMessage? {
    val completedMsgId = completedKey.substringBefore('#')
    val completedIdx = controller.timeline.indexOfFirst { it.record.messageIdHex == completedMsgId }
    if (completedIdx < 0) return null
    // Skip hidden chat rows and group system events before checking the next voice note.
    var nextIdx = completedIdx + 1
    while (nextIdx < controller.timeline.size &&
        (
            !controller.isVisibleConversationRow(controller.timeline[nextIdx]) ||
                MessageProjector.isGroupSystem(controller.timeline[nextIdx].record)
        )
    ) {
        nextIdx++
    }
    return controller.timeline.getOrNull(nextIdx)
}
