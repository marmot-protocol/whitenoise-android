package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentSetFor
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.forwardNativeOnlyCandidateIndices
import dev.ipf.whitenoise.android.state.restrictsLocalMessageActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import dev.ipf.whitenoise.android.ui.conversation.timelineRetentionExpiries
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

/** Outcome-aware viewer eligibility supporting albums that mix accepted references and retained local-only slots. */
@Suppress("LongParameterList")
internal fun mediaViewerForwardEligibility(
    page: MediaViewerPage,
    item: TimelineMessage,
    attachments: MessageAttachmentSet,
    available: Boolean,
    cachedAttachmentIndices: Set<Int>,
    retainedLocalOnlyIndices: Set<Int>,
    nowSeconds: ULong,
    editedText: String? = null,
): ForwardEligibility? {
    val sourceMatches =
        item.record.messageIdHex == page.messageIdHex &&
            attachments.accepted.firstOrNull { it.index == page.attachmentIndex }?.value == page.reference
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
            accepted = attachments.accepted,
            rejected = attachments.rejected,
            editedText = editedText,
            cachedAttachmentIndices = cachedAttachmentIndices,
            retainedLocalOnlyIndices = retainedLocalOnlyIndices,
            nativeSourceMessageIdHex = item.projected?.sourceMessageIdHex,
            nowSeconds = nowSeconds,
        )
    // Only missing local bytes offer a recovery step in the viewer.
    return eligibility.takeUnless {
        it is ForwardEligibility.Blocked && it.reason != ForwardBlockedReason.UnavailableAttachment
    }
}

/** A parent-owned picker admission boundary; true means the native picker accepted this exact source. */
internal class MediaViewerForwardActions(
    val eligibility: @Composable (MediaViewerPage) -> ForwardEligibility?,
    val forward: (MediaViewerPage) -> Boolean,
)

/** Resolves the live timeline row for [page] only while [owner] still matches [controller] and [appState]. */
private fun liveViewerForwardItem(
    page: MediaViewerPage,
    attached: Boolean,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): TimelineMessage? {
    val current = attached && owner.canForwardPage(page, controller, appState)
    return controller
        .takeIf { current && !it.restrictsLocalMessageActions }
        ?.timeline
        ?.firstOrNull { it.record.messageIdHex == page.messageIdHex }
}

/** Evaluates viewer forward eligibility for [page] against explicit [cachedIndices] without side effects. */
@Suppress("LongParameterList")
internal fun viewerForwardEligibilityWithCache(
    page: MediaViewerPage,
    item: TimelineMessage,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    atSeconds: ULong,
    cachedIndices: Set<Int>,
    retainedLocalOnlyIndices: Set<Int> = emptySet(),
): ForwardEligibility? {
    val attachments = controller.attachmentSetFor(item)
    val available =
        item.record.groupIdHex == owner.conversationId &&
            controller.isMessageMine(item.record) == page.mine &&
            page.messageIdHex !in controller.deletedMessageIds &&
            page.messageIdHex !in controller.pendingTimelineRemovedMessageIds
    return mediaViewerForwardEligibility(
        page,
        item,
        attachments,
        available,
        cachedIndices,
        retainedLocalOnlyIndices,
        atSeconds,
        controller.editsByTarget[page.messageIdHex]?.latestText,
    )
}

/** Pure eligibility lookup using settled native probe verdicts at one explicit cache [revision]. */
@Suppress("LongParameterList")
private fun viewerForwardEligibilityAtRevision(
    page: MediaViewerPage,
    attached: Boolean,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    nativeCache: MediaViewerForwardNativeCache,
    atSeconds: ULong,
    revision: Long,
): ForwardEligibility? {
    val item = liveViewerForwardItem(page, attached, owner, controller, appState) ?: return null
    val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
    val cached =
        nativeCache.cachedIndicesFor(
            messageIdHex = item.record.messageIdHex,
            candidateIndices = controller.forwardLocalCandidateIndices(item),
            nativeOnlyIndices = nativeOnly,
            accountRef = appState.activeAccountRef,
            runtimeGeneration = appState.runtimeGeneration,
            revision = revision,
        )
    return viewerForwardEligibilityWithCache(
        page,
        item,
        owner,
        controller,
        atSeconds,
        cached,
        retainedLocalOnlyIndices = cached.intersect(nativeOnly),
    )
}

/** Evaluates the open viewer picker's live submission gate against the live cache revision and clock. */
@Suppress("LongParameterList")
private fun viewerForwardCanSubmit(
    activeRequest: PendingForwardRequest?,
    activePage: MediaViewerPage?,
    attached: Boolean,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    nativeCache: MediaViewerForwardNativeCache,
): Boolean {
    val expected = activeRequest?.payloads?.singleOrNull()
    val atSeconds = (System.currentTimeMillis().coerceAtLeast(0L) / 1_000L).toULong()
    val liveEligibility =
        activePage?.let {
            viewerForwardEligibilityAtRevision(
                it,
                attached,
                owner,
                controller,
                appState,
                nativeCache,
                atSeconds,
                appState.mediaCacheRevision.value,
            )
        }
    return expected != null && (liveEligibility as? ForwardEligibility.Eligible)?.payload == expected
}

/** Builds a new [PendingForwardRequest] when [page] is currently eligible at the live cache revision. */
@Suppress("LongParameterList")
private fun buildViewerForwardRequest(
    page: MediaViewerPage,
    attached: Boolean,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    nativeCache: MediaViewerForwardNativeCache,
): PendingForwardRequest? {
    val atSeconds = (System.currentTimeMillis().coerceAtLeast(0L) / 1_000L).toULong()
    val liveEligibility =
        viewerForwardEligibilityAtRevision(
            page,
            attached,
            owner,
            controller,
            appState,
            nativeCache,
            atSeconds,
            appState.mediaCacheRevision.value,
        )
    val payload = (liveEligibility as? ForwardEligibility.Eligible)?.payload ?: return null
    return PendingForwardRequest(
        requestId = UUID.randomUUID().toString(),
        sourceAccountRef = requireNotNull(owner.accountRef),
        originGroupIdHex = owner.conversationId,
        payloads = listOf(payload),
        destinationAccountRef = null,
        selectedGroupIds = emptyList(),
    )
}

/** Builds the viewer's forward action callbacks without growing [rememberMediaViewerForwardActions]. */
@Suppress("LongParameterList")
private fun viewerForwardActions(
    attached: () -> Boolean,
    owner: ConversationMediaViewerOwner,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    nativeCache: MediaViewerForwardNativeCache,
    nowSeconds: ULong,
    mediaCacheRevision: androidx.compose.runtime.State<Long>,
    hasActiveRequest: () -> Boolean,
    onAcceptRequest: (MediaViewerPage, PendingForwardRequest) -> Unit,
): MediaViewerForwardActions =
    MediaViewerForwardActions(
        eligibility = { page ->
            if (hasActiveRequest()) {
                null
            } else {
                val revision = mediaCacheRevision.value
                val item = liveViewerForwardItem(page, attached(), owner, controller, appState)
                nativeCache.ObserveProbe(item, appState.activeAccountRef, appState.runtimeGeneration, revision)
                viewerForwardEligibilityAtRevision(
                    page,
                    attached(),
                    owner,
                    controller,
                    appState,
                    nativeCache,
                    nowSeconds,
                    revision,
                )
            }
        },
        forward = { page ->
            val created =
                if (hasActiveRequest()) {
                    null
                } else {
                    buildViewerForwardRequest(page, attached(), owner, controller, appState, nativeCache)
                }
            if (created != null) {
                onAcceptRequest(page, created)
                true
            } else {
                false
            }
        },
    )

/**
 * Keeps the existing encrypted forward request and picker outside the transient media dialog.
 * Source changes cancel the request; native forwarding still owns destination selection, retention,
 * transport, retry, and process recreation. No saved-state Bundle receives message content.
 */
@Composable
@Suppress("LongMethod")
internal fun rememberMediaViewerForwardActions(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): MediaViewerForwardActions {
    val owner = rememberMediaViewerActionOwner(controller, appState)
    var attached by remember(controller) { mutableStateOf(true) }
    var request by remember(controller) { mutableStateOf<PendingForwardRequest?>(null) }
    var requestedPage by remember(controller) { mutableStateOf<MediaViewerPage?>(null) }
    val retentionExpiries = remember(controller.timeline) { controller.timelineRetentionExpiries() }
    val nowSeconds = rememberForwardEligibilityNowSeconds(retentionExpiries)
    val mediaCacheRevision = appState.mediaCacheRevision.collectAsState()
    val nativeCache = rememberMediaViewerForwardNativeCache(controller)

    DisposableEffect(controller) {
        onDispose {
            attached = false
            val ownerChanged =
                appState.activeAccountRef != owner.accountRef ||
                    appState.runtimeGeneration != owner.runtimeGeneration
            if (ownerChanged) request?.let { appState.forwardRequestPersistence.discard(it.requestId) }
        }
    }
    val activeRequest = request
    val activePage = requestedPage
    val activeItem = activePage?.let { liveViewerForwardItem(it, attached, owner, controller, appState) }
    val requestRevision = if (activeRequest != null) mediaCacheRevision.value else 0L
    val settled =
        activePage?.let {
            viewerForwardEligibilityAtRevision(
                it,
                attached,
                owner,
                controller,
                appState,
                nativeCache,
                nowSeconds,
                requestRevision,
            )
        }
    val prospective = prospectiveViewerForwardEligibility(activePage, activeItem, owner, controller, nowSeconds)
    val canSubmit = {
        viewerForwardCanSubmit(activeRequest, activePage, attached, owner, controller, appState, nativeCache)
    }
    val discard = {
        request = null
        requestedPage = null
    }
    MediaViewerForwardRequestHost(
        appState = appState,
        owner = owner,
        activeRequest = activeRequest,
        requestedItem = activeItem,
        settledEligibility = settled,
        prospectiveEligibility = prospective,
        nativeCache = nativeCache,
        revision = requestRevision,
        canSubmit = canSubmit,
        sourceActionsRestricted = { controller.restrictsLocalMessageActions },
        onDiscard = discard,
    )
    return viewerForwardActions(
        { attached },
        owner,
        controller,
        appState,
        nativeCache,
        nowSeconds,
        mediaCacheRevision,
        { request != null },
        { page, created ->
            requestedPage = page
            request = created
        },
    )
}
