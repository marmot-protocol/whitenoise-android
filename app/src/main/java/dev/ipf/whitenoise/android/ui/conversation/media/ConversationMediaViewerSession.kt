package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendMotion
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationSurfaceState

/** Identity boundary that prevents a viewer session from crossing account or conversation generations. */
internal data class ConversationMediaViewerOwner(
    val accountRef: String?,
    val conversationId: String,
    val runtimeGeneration: Int,
)

/** Source-epoch-independent identity for one attachment in the conversation gallery. */
internal data class ConversationMediaViewerAttachmentId(
    val messageIdHex: String,
    val attachmentIndex: Int,
)

/** Immutable input emitted when a timeline visual is selected, even while its bytes are pending. */
internal data class ConversationMediaViewerOpenRequest(
    val messageIdHex: String,
    val attachments: List<IndexedValue<MediaAttachmentReferenceFfi>>,
    val tappedAttachmentIndex: Int,
    val sender: String,
    val recordedAt: ULong,
    val mine: Boolean,
) {
    val openingAttachment: ConversationMediaViewerAttachmentId?
        get() =
            attachments
                .firstOrNull { it.index == tappedAttachmentIndex && it.index >= 0 }
                ?.let { ConversationMediaViewerAttachmentId(messageIdHex, it.index) }
}

/** Active request plus the logical page selected within its generation-fenced viewer. */
internal data class ConversationMediaViewerActiveSession(
    val sessionId: Long,
    val request: ConversationMediaViewerOpenRequest,
    val selectedAttachment: ConversationMediaViewerAttachmentId,
)

/**
 * Owns one bounded, non-saveable conversation media session above lazy timeline rows.
 * Session ids reject callbacks from a previously dismissed/replaced viewer; logical
 * attachment ids deliberately exclude `sourceEpoch` so authoritative references can refresh in place.
 */
@Stable
internal class ConversationMediaViewerSessionState(
    val owner: ConversationMediaViewerOwner,
    private val onOpened: () -> Unit = {},
) {
    var active by mutableStateOf<ConversationMediaViewerActiveSession?>(null)
        private set

    val thumbnails = MediaViewerThumbnailRegistry()

    /** Where closed videos stopped; it outlives each viewer so reopening one resumes it. */
    val videoPositions = VideoResumePositions()

    private var nextSessionId = 0L

    /** Opens a valid request, or refreshes the same logical opening attachment without replacing its session. */
    fun open(request: ConversationMediaViewerOpenRequest): Boolean {
        if (owner.accountRef.isNullOrBlank() || owner.conversationId.isBlank()) return false
        val openingAttachment = request.openingAttachment
        return if (request.messageIdHex.isBlank() || openingAttachment == null) {
            false
        } else {
            val retainedRequest = request.copy(attachments = request.attachments.toList())
            val current = active
            active =
                if (current?.request?.openingAttachment == openingAttachment) {
                    current.copy(request = retainedRequest)
                } else {
                    ConversationMediaViewerActiveSession(
                        sessionId = ++nextSessionId,
                        request = retainedRequest,
                        selectedAttachment = openingAttachment,
                    )
                }
            if (active?.sessionId != current?.sessionId) onOpened()
            true
        }
    }

    /** Records a settled pager page only when it belongs to the currently active viewer generation. */
    fun selectPage(
        sessionId: Long,
        attachment: ConversationMediaViewerAttachmentId,
    ): Boolean {
        val current = active ?: return false
        return if (
            current.sessionId != sessionId || attachment.messageIdHex.isBlank() || attachment.attachmentIndex < 0
        ) {
            false
        } else {
            if (current.selectedAttachment != attachment) {
                active = current.copy(selectedAttachment = attachment)
            }
            true
        }
    }

    /** Dismisses exactly the active generation and rejects duplicate or stale callbacks. */
    fun dismiss(sessionId: Long): Boolean {
        val current = active ?: return false
        return if (current.sessionId != sessionId) {
            false
        } else {
            active = null
            true
        }
    }
}

/**
 * Creates fresh fail-closed session state whenever its account, conversation, or runtime generation changes, and
 * drops video positions of messages in [removedMessageIds], read outside composition.
 */
@Composable
internal fun rememberConversationMediaViewerSessionState(
    owner: ConversationMediaViewerOwner,
    onOpened: () -> Unit = {},
    removedMessageIds: () -> Set<String> = { emptySet() },
): ConversationMediaViewerSessionState {
    val latestOpened by rememberUpdatedState(onOpened)
    val state = remember(owner) { ConversationMediaViewerSessionState(owner) { latestOpened() } }
    val latestRemovedMessageIds by rememberUpdatedState(removedMessageIds)
    LaunchedEffect(state) {
        snapshotFlow { latestRemovedMessageIds() }.collect(state.videoPositions::forgetMessages)
    }
    return state
}

/**
 * Session state for [controller]'s conversation. It forgets video positions of messages deleted here or removed
 * by the engine, and refuses them for rows the controller reports gone, such as deletions by others or expiry.
 */
@Composable
internal fun rememberConversationMediaViewerSessionState(
    controller: ConversationController,
    accountRef: String?,
    runtimeGeneration: Int,
    onOpened: () -> Unit = {},
): ConversationMediaViewerSessionState =
    rememberConversationMediaViewerSessionState(
        owner = ConversationMediaViewerOwner(accountRef, controller.group.groupIdHex, runtimeGeneration),
        removedMessageIds = { controller.deletedMessageIds + controller.pendingTimelineRemovedMessageIds },
        onOpened = onOpened,
    ).also { it.videoPositions.isMessageGone = controller::isRetainedRowGone }

/** Updates the shared pane owner before the local dialog composes. */
@Composable
internal fun rememberGiphyViewer(identity: Any): Pair<Boolean, (Boolean) -> Unit> {
    val surface = LocalConversationSurfaceState.current
    var open by remember(identity) { mutableStateOf(false) }
    return open to { visible ->
        if (visible && !open) surface?.onMediaOpened()
        open = visible
    }
}

/**
 * Mounts the active viewer outside the lazy row and keys its playback subtree only to a deliberate new open. The
 * subtree reads the session's video positions, which survive its disposal.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ConversationMediaViewerSessionHost(
    state: ConversationMediaViewerSessionState,
    content: @Composable (ConversationMediaViewerActiveSession) -> Unit,
) {
    val active = state.active ?: return
    CompositionLocalProvider(LocalVideoResumePositions provides state.videoPositions) {
        key(active.sessionId) { content(active) }
    }
}

/**
 * Observes modal visibility in its own restart scope rather than invalidating an idle transcript.
 * Retiring an actual text flight may still update its owner. The guard commits before the next draw.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ComposerSendMotionMediaGate(
    motion: ComposerSendMotion,
    state: ConversationMediaViewerSessionState,
    enabled: Boolean,
) {
    val eligible = enabled && state.active == null
    SideEffect { motion.enabled = eligible }
}
