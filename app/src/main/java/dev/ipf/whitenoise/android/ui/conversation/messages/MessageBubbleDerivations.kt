package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.forwardMediaNeedsLocalBytes
import dev.ipf.whitenoise.android.core.pollCopyText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndices
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest

// These calculations used to sit inside MessageBubble's remember blocks, which are inlined into the bubble's own
// bytecode. Keeping them here holds MessageBubble below ART's per-method compile limit (#3150).

/**
 * The body text a bubble shows: its tombstone or invalidation notice, the latest edit of a kind-9 chat, else the
 * projected or raw message body.
 *
 * The projection path receives the deleted and invalidated copy, while the raw fallback keeps the caller's copy.
 */
@Suppress("LongParameterList") // Each input is supplied by the calling bubble's remember block.
internal fun messageBubbleDisplayedBody(
    item: TimelineMessage,
    deleted: Boolean,
    persistedFailure: Boolean,
    editState: EditState?,
    textCopy: MessageTextCopy,
    deletedBodyText: String,
    invalidatedBodyText: String,
): String =
    when {
        // Check `deleted` first so the optimistic tombstone (from
        // controller.deletedMessageIds) renders immediately on tap.
        deleted -> deletedBodyText
        persistedFailure -> invalidatedBodyText
        // Edit overlay wins over both projected and raw plaintext.
        // We don't go through MessageProjector here — the edit
        // payload is plain text by spec; MessageBubble re-parses
        // markdown when record.contentTokens is populated, but
        // for kind-9 edits the body is the latest version verbatim.
        editState != null && item.record.kind == CHAT_MESSAGE_KIND -> editState.latestText
        // Rich cards consume valid envelopes; rejected ones still need their URL for Markdown fallback.
        item.record.kind == CHAT_MESSAGE_KIND &&
            RemoteGiphyMedia.isEnvelopeText(
                item.record.plaintext,
            ) -> item.record.plaintext
        item.projected != null ->
            TimelineProjector.displayBody(
                item.projected,
                textCopy.copy(
                    deleted = deletedBodyText,
                    invalidated = invalidatedBodyText,
                ),
            )
        else -> MessageProjector.displayBody(item.record, textCopy)
    }

/**
 * Whether whole-message Copy has anything to put on the clipboard. A poll copies its question and options, so a
 * deleted, failed or malformed poll offers no Copy rather than its bare label, and neither does a sticker without a
 * caption; every other bubble copies the [displayedBody] it shows.
 */
internal fun messageBubbleCanCopyText(
    item: TimelineMessage,
    deleted: Boolean,
    persistedFailure: Boolean,
    displayedBody: String,
    textCopy: MessageTextCopy,
): Boolean =
    when {
        deleted -> false
        MessageProjector.isPollKind(item.record.kind) ->
            !persistedFailure && item.projected?.poll?.let { pollCopyText(it, textCopy) } != null
        // A bare sticker shows its "Sticker" label, which is not message text.
        MessageProjector.isBareSticker(item.record) -> false
        else -> displayedBody.isNotBlank()
    }

/** Lazily projects eligibility for menu/accessibility and rechecks the source on gesture commit. */
internal class MessageBubbleForwardAvailability(
    val eligibility: State<ForwardEligibility>,
    val isReprobing: State<Boolean>,
    val resolvePayload: () -> ForwardMessagePayload?,
)

/** Tracks live host-cached plus revision-matched native-retained indices for locator-less bubble attachments. */
internal class BubbleLocalForwardCacheState(
    val cachedSources: State<Set<Int>>,
    val isProbing: State<Boolean>,
    val readCurrent: () -> Set<Int>,
)

/** Settled native probe verdict scoped to one account, runtime generation and media cache revision. */
private data class BubbleNativeProbeVerdict(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val revision: Long,
    val available: Set<Int>,
)

/** Observes host and native retained availability only for locator-less attachments on [messageId]. */
@Composable
private fun rememberBubbleLocalForwardCacheState(
    messageId: String,
    cacheOnlyIndices: List<Int>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): BubbleLocalForwardCacheState {
    val readHostCache =
        remember(messageId, cacheOnlyIndices, controller) {
            { cacheOnlyIndices.filterTo(mutableSetOf()) { controller.hasCachedAttachment(messageId, it) } }
        }
    val cachedSources = remember(readHostCache) { mutableStateOf<Set<Int>>(readHostCache()) }
    val probedNative = remember(readHostCache) { mutableStateOf<BubbleNativeProbeVerdict?>(null) }
    val isProbing = remember(readHostCache) { mutableStateOf(false) }
    if (cacheOnlyIndices.isNotEmpty()) {
        LaunchedEffect(readHostCache, appState) {
            appState.mediaCacheRevision.collectLatest { revision ->
                probeBubbleLocalForwardRevision(
                    messageId,
                    cacheOnlyIndices,
                    revision,
                    controller,
                    appState,
                    readHostCache,
                    cachedSources,
                    probedNative,
                    isProbing,
                )
            }
        }
    }
    return remember(readHostCache, cachedSources, probedNative, isProbing, appState) {
        BubbleLocalForwardCacheState(
            cachedSources = cachedSources,
            isProbing = isProbing,
            readCurrent = {
                val account = appState.activeAccountRef
                val generation = appState.runtimeGeneration
                val revision = appState.mediaCacheRevision.value
                val native =
                    probedNative.value
                        ?.takeIf {
                            it.accountRef == account &&
                                it.runtimeGeneration == generation &&
                                it.revision == revision
                        }?.available
                        .orEmpty()
                readHostCache() + native
            },
        )
    }
}

/** Probes one cache revision for a bubble's locator-less attachments while keeping [isProbing] accurate. */
@Suppress("LongParameterList")
private suspend fun probeBubbleLocalForwardRevision(
    messageId: String,
    cacheOnlyIndices: List<Int>,
    revision: Long,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    readHostCache: () -> Set<Int>,
    cachedSources: androidx.compose.runtime.MutableState<Set<Int>>,
    probedNative: androidx.compose.runtime.MutableState<BubbleNativeProbeVerdict?>,
    isProbing: androidx.compose.runtime.MutableState<Boolean>,
) {
    val account = appState.activeAccountRef
    val generation = appState.runtimeGeneration
    val hostCached = readHostCache()
    val missing = cacheOnlyIndices.filterNot(hostCached::contains)
    if (missing.isEmpty()) {
        isProbing.value = false
        probedNative.value = BubbleNativeProbeVerdict(account, generation, revision, emptySet())
        cachedSources.value = hostCached
        return
    }
    val previous = probedNative.value
    val sameOwnerAsPrevious =
        (previous != null && previous.accountRef == account && previous.runtimeGeneration == generation) ||
            (previous == null && cachedSources.value.isNotEmpty() && controller.boundAccountRef == account)
    if (!sameOwnerAsPrevious) {
        cachedSources.value = hostCached
    } else if (hostCached.isNotEmpty()) {
        cachedSources.value = cachedSources.value + hostCached
    }
    isProbing.value = true
    val nativeCached =
        try {
            controller.resolveLocalForwardAttachmentIndices(messageId, missing)
        } finally {
            isProbing.value = false
        }
    val stillSameOwner = appState.activeAccountRef == account && appState.runtimeGeneration == generation
    if (stillSameOwner) {
        probedNative.value = BubbleNativeProbeVerdict(account, generation, revision, nativeCached)
        cachedSources.value = readHostCache() + nativeCached
    } else {
        probedNative.value = null
        cachedSources.value = emptySet()
    }
}

/** Deadline and cache signals invalidate eligibility only where a forward affordance actually reads it. */
@Composable
@Suppress("LongParameterList")
internal fun rememberMessageBubbleForwardAvailability(
    item: TimelineMessage,
    editState: EditState?,
    deleted: Boolean,
    invalidated: Boolean,
    persistedFailure: Boolean,
    attachments: MessageAttachmentSet,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): MessageBubbleForwardAvailability {
    val expiry = item.record.retentionExpiresAt?.takeIf { it > 0uL }
    val deadline =
        if (expiry != null) rememberForwardEligibilityNowSeconds(listOf(expiry)) else 0uL
    val messageId = item.record.messageIdHex
    val cacheOnlyIndices =
        remember(attachments) {
            attachments.accepted.mapNotNull { entry ->
                entry.index.takeIf { forwardMediaNeedsLocalBytes(entry.value) }
            }
        }
    val cacheState = rememberBubbleLocalForwardCacheState(messageId, cacheOnlyIndices, controller, appState)
    return remember(item, editState, deleted, invalidated, persistedFailure, attachments, cacheState, deadline) {
        fun resolve(cached: Set<Int>) =
            messageBubbleForwardEligibility(
                item = item,
                editState = editState,
                deleted = deleted,
                invalidated = invalidated,
                persistedFailure = persistedFailure,
                attachments = attachments,
                cachedAttachmentIndices = cached,
                nowSeconds = (System.currentTimeMillis() / MILLIS_PER_SECOND).toULong(),
            )
        MessageBubbleForwardAvailability(
            eligibility = derivedStateOf(structuralEqualityPolicy()) { resolve(cacheState.cachedSources.value) },
            isReprobing = cacheState.isProbing,
            resolvePayload = {
                resolveLiveBubbleForwardPayload(
                    controller = controller,
                    fallbackItem = item,
                    fallbackEditState = editState,
                    fallbackDeleted = deleted,
                    fallbackInvalidated = invalidated,
                    fallbackPersistedFailure = persistedFailure,
                    fallbackAttachments = attachments,
                    cachedAttachmentIndices = cacheState.readCurrent(),
                )
            },
        )
    }
}

private const val MILLIS_PER_SECOND = 1000L

/**
 * Whether a bubble can be forwarded and, when it cannot, why. A deleted, invalidated or failed committed message is
 * unsupported, and a failed send that still carries pending media is a failed attachment. A pending send forwards its
 * accepted text and blocks pending media. Any other unconfirmed row, including a sent message whose edit is in flight,
 * is a pending attachment when it carries pending media and unsupported otherwise. A sent or received message defers
 * to the projector with its cached attachments.
 */
@Suppress("LongParameterList") // Each input is supplied by the calling bubble's remember block.
internal fun messageBubbleForwardEligibility(
    item: TimelineMessage,
    editState: EditState?,
    deleted: Boolean,
    invalidated: Boolean,
    persistedFailure: Boolean,
    attachments: MessageAttachmentSet,
    cachedAttachmentIndices: Set<Int>,
    nowSeconds: ULong,
): ForwardEligibility {
    val record = item.record
    val failedCommittedMessage = persistedFailure && !MessageProjector.isPendingMedia(record)
    return when {
        deleted || invalidated || failedCommittedMessage -> ForwardEligibility.Blocked(ForwardBlockedReason.Unsupported)
        persistedFailure -> ForwardEligibility.Blocked(ForwardBlockedReason.FailedAttachment)
        item.isPendingSend ->
            MessageProjector.pendingForwardEligibility(
                message = record,
                mediaReferences = attachments.references,
                editedText = editState?.latestText?.takeIf { record.kind == CHAT_MESSAGE_KIND },
                nowSeconds = nowSeconds,
            )
        item.status != MessageStatus.Received && item.status != MessageStatus.Sent ->
            ForwardEligibility.Blocked(
                if (MessageProjector.isPendingMedia(record)) {
                    ForwardBlockedReason.PendingAttachment
                } else {
                    ForwardBlockedReason.Unsupported
                },
            )
        else ->
            MessageProjector.forwardEligibility(
                message = record,
                mediaReferences = attachments.references,
                editedText = editState?.latestText?.takeIf { record.kind == CHAT_MESSAGE_KIND },
                cachedAttachmentIndices = cachedAttachmentIndices,
                nowSeconds = nowSeconds,
            )
    }
}

/** Keeps a bubble's link tap coordinator through recomposition and cancels pending activation when it is disposed. */
@Composable
internal fun rememberMessageBubbleTtsLinkTapCoordinator(
    messageIdHex: String,
    scope: CoroutineScope,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): TtsLinkTapCoordinator {
    val coordinator =
        remember(messageIdHex, scope, appState, controller.group.groupIdHex) {
            messageBubbleTtsLinkTapCoordinator(scope, appState, controller)
        }
    DisposableEffect(coordinator) {
        onDispose { coordinator.cancelPendingActivation() }
    }
    return coordinator
}

/**
 * Defers a bubble's link activation while this conversation owns read-aloud, so a double tap can seek instead of
 * opening the link. Ownership is read when a tap arrives, not when the coordinator is created.
 */
internal fun messageBubbleTtsLinkTapCoordinator(
    scope: CoroutineScope,
    appState: WhiteNoiseAppState,
    controller: ConversationController,
): TtsLinkTapCoordinator =
    TtsLinkTapCoordinator(
        scope = scope,
        isReadAloudActive = {
            val state = appState.ttsController.state.value
            (state is TtsState.Speaking || state is TtsState.Paused) &&
                appState.ownsTtsAutoReadSession(controller.group.groupIdHex)
        },
        doubleTapTimeoutMillis =
            android.view.ViewConfiguration
                .getDoubleTapTimeout()
                .toLong(),
    )

/**
 * Whether [item] may be sent to automatic offline translation without an explicit per-message tap.
 * Own sends, read-only previews and disappearing messages stay manual-only so ephemeral plaintext
 * does not cross the AIDL boundary automatically.
 */
internal fun messageBubbleAutomaticTranslationEligible(
    item: TimelineMessage,
    mine: Boolean,
    readOnly: Boolean,
): Boolean = !mine && !readOnly && !isDisappearingTimelineMessage(item)

/** Whether [item] carries any disappearing-message retention policy or expiry deadline. */
private fun isDisappearingTimelineMessage(item: TimelineMessage): Boolean =
    item.record.retentionExpiresAt?.let { it > 0uL } == true ||
        item.record.retentionSeconds?.let { it > 0uL } == true ||
        item.projected?.retentionExpiresAt?.let { it > 0uL } == true ||
        item.projected?.retentionSeconds?.let { it > 0uL } == true ||
        item.retentionAtSendSeconds?.let { it > 0uL } == true

private const val CHAT_MESSAGE_KIND = 9uL
