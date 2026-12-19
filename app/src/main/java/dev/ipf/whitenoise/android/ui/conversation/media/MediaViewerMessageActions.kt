package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentsFor
import dev.ipf.whitenoise.android.state.mediaReferencesFor
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardMessageSheet
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import java.util.UUID

/** Capture the opening account and runtime once for each retained controller. */
@Composable
internal fun rememberMediaViewerActionOwner(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): ConversationMediaViewerOwner =
    remember(controller) {
        ConversationMediaViewerOwner(
            controller.boundAccountRef,
            controller.group.groupIdHex,
            appState.runtimeGeneration,
        )
    }

/** Rejects detached or replaced-page callbacks, including changes to epoch, reference, and mine. */
internal class MediaViewerActionGate(
    private val owner: ConversationMediaViewerOwner,
) {
    var currentPage: MediaViewerPage? = null

    @Volatile private var attached = true

    /** Detaches the actions from the viewer. */
    fun close() {
        attached = false
    }

    /** Owner lifetime remains independent of page changes during an explicit export. */
    fun ownerIsCurrent(currentOwner: ConversationMediaViewerOwner): Boolean {
        val account = owner.accountRef
        return attached && account != null && currentOwner == owner
    }

    /** A cross-chat export follows its source controller's retained account/runtime and teardown lifetime. */
    fun sourceOwnerIsCurrent(
        page: MediaViewerPage,
        currentOwner: ConversationMediaViewerOwner,
        sourceController: ConversationController,
    ): Boolean = ownerIsCurrent(currentOwner) && owner.matchesPageSource(page, sourceController)

    /** Runs [action] for the page when the owner is still current. */
    fun dispatch(
        page: MediaViewerPage,
        currentOwner: ConversationMediaViewerOwner,
        action: (MediaViewerPage) -> Unit,
    ) {
        val ownerMatches = ownerIsCurrent(currentOwner)
        if (ownerMatches && currentPage == page) action(page)
    }
}

/** The page's render binding remains valid during visual exit after new actions have been retired. */
internal fun ConversationMediaViewerOwner.matchesPageSource(
    page: MediaViewerPage,
    sourceController: ConversationController,
): Boolean =
    accountRef != null &&
        sourceController.ownsRetainedForegroundPresentation &&
        sourceController.boundAccountRef == accountRef &&
        sourceController.group.groupIdHex.equals(page.groupIdHex ?: conversationId, ignoreCase = true)

/** Binds viewer forwarding to the active account, runtime and original conversation. */
private fun ConversationMediaViewerOwner.canForwardPage(
    page: MediaViewerPage,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): Boolean =
    matchesPageSource(page, controller) &&
        appState.activeAccountRef == accountRef &&
        appState.runtimeGeneration == runtimeGeneration &&
        controller.group.groupIdHex == conversationId

/** The viewer forwards a complete native source message, never a renumbered subset of its album. */
@Suppress("LongParameterList")
internal fun mediaViewerForwardEligibility(
    page: MediaViewerPage,
    item: TimelineMessage,
    references: List<MediaAttachmentReferenceFfi>,
    available: Boolean,
    cachedAttachmentIndices: Set<Int>,
    nowSeconds: ULong,
    editedText: String? = null,
): ForwardEligibility? {
    val sourceMatches =
        item.record.messageIdHex == page.messageIdHex &&
            references.getOrNull(page.attachmentIndex) == page.reference
    val recordEpoch = item.record.sourceEpoch?.takeIf { it > 0uL }
    val epochMatches = recordEpoch == null || recordEpoch == page.reference.sourceEpoch
    val committed = item.status == MessageStatus.Sent || item.status == MessageStatus.Received
    val invalid =
        item.record.invalidated || item.projected?.deleted == true || item.projected?.invalidationStatus != null
    val sourceIntact = sourceMatches && epochMatches && committed && !invalid
    if (!available || !sourceIntact) return null
    val eligibility =
        MessageProjector.forwardEligibility(
            message = item.record,
            mediaReferences = references,
            editedText = editedText,
            cachedAttachmentIndices = cachedAttachmentIndices,
            nowSeconds = nowSeconds,
        )
    // Only missing local bytes offer a recovery step in the viewer.
    return eligibility.takeUnless {
        it is ForwardEligibility.Blocked && it.reason != ForwardBlockedReason.UnavailableAttachment
    }
}

/** A parent-owned picker admission boundary; true means the native picker accepted this exact source. */
internal class MediaViewerForwardActions(
    val eligibility: (MediaViewerPage) -> ForwardEligibility?,
    val forward: (MediaViewerPage) -> Boolean,
)

/**
 * Keeps the existing encrypted forward request and picker outside the transient media dialog.
 * Source changes cancel the request; native forwarding still owns destination selection, retention,
 * transport, retry, and process recreation. No saved-state Bundle receives message content.
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun rememberMediaViewerForwardActions(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): MediaViewerForwardActions {
    val owner = rememberMediaViewerActionOwner(controller, appState)
    var attached by remember(controller) { mutableStateOf(true) }
    var request by remember(controller) { mutableStateOf<PendingForwardRequest?>(null) }
    var requestedPage by remember(controller) { mutableStateOf<MediaViewerPage?>(null) }
    val retentionExpiries =
        remember(controller.timeline) {
            controller.timeline.mapNotNull { it.record.retentionExpiresAt }
        }
    val nowSeconds = rememberForwardEligibilityNowSeconds(retentionExpiries)
    val mediaCacheRevision = appState.mediaCacheRevision.collectAsState()

    /**
     * Cache lookup for a forward payload. Its `.value` read is the subscription: it makes only the composition
     * building a payload, an open viewer or a pending request, observe cache changes, not the screen holding these
     * actions. Keep the read, since dropping it leaves a stale Forward action.
     */
    fun hasCachedAttachment(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        mediaCacheRevision.value
        return controller.hasCachedAttachment(messageIdHex, attachmentIndex)
    }

    /** The same live source and cache checks apply to rendering, tapping and keeping a picker open. */
    fun eligibilityFor(
        page: MediaViewerPage,
        atSeconds: ULong,
    ): ForwardEligibility? {
        val current = attached && owner.canForwardPage(page, controller, appState)
        val item =
            controller
                .takeIf { current && !it.restrictsLocalMessageActions }
                ?.timeline
                ?.firstOrNull { it.record.messageIdHex == page.messageIdHex } ?: return null
        val references = controller.mediaReferencesFor(item)
        val available =
            item.record.groupIdHex == owner.conversationId &&
                controller.isMessageMine(item.record) == page.mine &&
                page.messageIdHex !in controller.deletedMessageIds &&
                page.messageIdHex !in controller.pendingTimelineRemovedMessageIds
        return mediaViewerForwardEligibility(
            page,
            item,
            references,
            available,
            controller
                .attachmentsFor(item)
                .map { it.index }
                .filterTo(mutableSetOf()) { hasCachedAttachment(page.messageIdHex, it) },
            atSeconds,
            controller.editsByTarget[page.messageIdHex]?.latestText,
        )
    }

    /** Returns the whole message only while this page still belongs to the viewer and forwarding is allowed. */
    fun payloadFor(
        page: MediaViewerPage,
        atSeconds: ULong,
    ): ForwardMessagePayload? = (eligibilityFor(page, atSeconds) as? ForwardEligibility.Eligible)?.payload

    DisposableEffect(controller) {
        onDispose {
            attached = false
            // A changed owner must not leave a request that can surface under another account/runtime.
            val changedOwner =
                appState.activeAccountRef != owner.accountRef ||
                    appState.runtimeGeneration != owner.runtimeGeneration
            if (changedOwner) {
                request?.let { appState.forwardRequestPersistence.discard(it.requestId) }
            }
        }
    }
    val activeRequest = request
    val currentPayload = requestedPage?.let { payloadFor(it, nowSeconds) }
    val requestValid = activeRequest != null && activeRequest.payloads.singleOrNull() == currentPayload
    LaunchedEffect(activeRequest?.requestId, requestValid) {
        if (activeRequest != null && !requestValid) {
            appState.forwardRequestPersistence.discard(activeRequest.requestId)
            request = null
            requestedPage = null
        }
    }
    if (activeRequest != null && requestValid) {
        ForwardMessageSheet(
            appState = appState,
            payloads = activeRequest.payloads,
            sourceAccountRef = owner.accountRef,
            originGroupIdHex = owner.conversationId,
            newRequestId = activeRequest.requestId,
            sourceActionsRestricted = { controller.restrictsLocalMessageActions },
            onDismiss = {
                request = null
                requestedPage = null
            },
        )
    }
    return MediaViewerForwardActions(
        eligibility = { if (request == null) eligibilityFor(it, nowSeconds) else null },
        forward = { page ->
            val payload = payloadFor(page, (System.currentTimeMillis().coerceAtLeast(0L) / 1_000L).toULong())
            if (request != null || payload == null) {
                false
            } else {
                requestedPage = page
                request =
                    PendingForwardRequest(
                        requestId = UUID.randomUUID().toString(),
                        sourceAccountRef = requireNotNull(owner.accountRef),
                        originGroupIdHex = owner.conversationId,
                        payloads = listOf(payload),
                        destinationAccountRef = null,
                        selectedGroupIds = emptyList(),
                    )
                true
            }
        },
    )
}
