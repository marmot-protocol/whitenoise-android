package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.AttachmentBodyRetiredException
import dev.ipf.whitenoise.android.media.AttachmentLoadTarget
import dev.ipf.whitenoise.android.media.PlaybackAttachmentOwner
import dev.ipf.whitenoise.android.media.retryAfterAttachmentCleanup
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.nativeAttachmentSourceId
import kotlinx.coroutines.Job
import java.io.File
import java.io.IOException

private val defaultVideoCacheProbe: VideoAttachmentCacheProbe = ::cachedVideoAttachmentFile

/** Captures the account fence and authoritative source alias before playback materialization. */
internal fun ConversationController.capturePlaybackAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
): Pair<PlaybackAttachmentOwner, AttachmentBodyFence.Token> {
    val account = boundAccountRef?.takeIf(String::isNotBlank) ?: playbackUnavailable("Playback account unavailable")
    val token =
        AttachmentBodyFence.capture(account) ?: throw AttachmentBodyRetiredException("Attachment cleanup in progress")
    val source = nativeAttachmentSourceId(messageIdHex) ?: messageIdHex
    if (!AttachmentBodyFence.isCurrent(token)) throw AttachmentBodyRetiredException("Attachment body retired")
    return PlaybackAttachmentOwner(account, group.groupIdHex, messageIdHex, source, attachmentIndex) to token
}

/**
 * Runs one playback load with its owner and body token, and once more if a cleanup that did not remove this
 * attachment interrupted it. Both runs belong to the account bound at the start.
 */
internal suspend fun ConversationController.loadPlaybackAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
    ciphertextSha256: String?,
    load: suspend (PlaybackAttachmentOwner, AttachmentBodyFence.Token) -> File,
): File {
    val account = boundAccountRef?.takeIf(String::isNotBlank) ?: playbackUnavailable("Playback account unavailable")
    val source = nativeAttachmentSourceId(messageIdHex) ?: messageIdHex
    val target = PlaybackAttachmentOwner(account, group.groupIdHex, messageIdHex, source, attachmentIndex)
    return retryAfterAttachmentCleanup(account, listOf(AttachmentLoadTarget(target, ciphertextSha256))) {
        val (owner, token) = capturePlaybackAttachment(messageIdHex, attachmentIndex)
        load(owner, token)
    }
}

/** Resolves a cached video copy scoped to this controller's active account and chat. */
internal fun ConversationController.cachedOwnedVideoFile(
    context: Context,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
): File? {
    val account = boundAccountRef?.takeIf(String::isNotBlank) ?: return null
    return cachedVideoAttachmentFile(context, messageIdHex, attachmentIndex, reference, account, group.groupIdHex)
}

/**
 * Resolves the video cache probe for [controller], scoping non-blank production accounts to their account and chat
 * while preserving custom probes and custom test [videoFileResolver] seams.
 */
internal fun videoCacheProbeForController(
    controller: ConversationController,
    probe: VideoAttachmentCacheProbe = defaultVideoCacheProbe,
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
): VideoAttachmentCacheProbe {
    val account = controller.boundAccountRef?.takeIf(String::isNotBlank)
    val group = controller.group.groupIdHex
    return if (account != null && probe == defaultVideoCacheProbe && videoFileResolver == ::resolveVideoViewerFile) {
        { context, messageIdHex, attachmentIndex, reference ->
            cachedVideoAttachmentFile(context, messageIdHex, attachmentIndex, reference, account, group)
        }
    } else {
        probe
    }
}

/** Scopes the default video cache probe to [controller]'s active account and chat, preserving custom test seams. */
@Composable
internal fun rememberOwnedVideoProbe(
    controller: ConversationController,
    probe: VideoAttachmentCacheProbe = defaultVideoCacheProbe,
    videoFileResolver: VideoViewerFileResolver = ::resolveVideoViewerFile,
): VideoAttachmentCacheProbe {
    val account = controller.boundAccountRef?.takeIf(String::isNotBlank)
    val group = controller.group.groupIdHex
    return remember(account, group, probe, videoFileResolver) {
        videoCacheProbeForController(controller, probe, videoFileResolver)
    }
}

/** Remembers a cancellable job slot that cancels when the host stops or leaves composition. */
@Composable
internal fun rememberStopCancelledJob(
    key1: Any?,
    key2: Any?,
    key3: Any?,
): MutableState<Job?> =
    remember(key1, key2, key3) { mutableStateOf<Job?>(null) }
        .also { cancelJobOnStopOrDisposeEffect(it) }

/** Rejects playback materialization when account ownership or body generation is no longer valid. */
private fun playbackUnavailable(message: String): Nothing = throw IOException(message)
