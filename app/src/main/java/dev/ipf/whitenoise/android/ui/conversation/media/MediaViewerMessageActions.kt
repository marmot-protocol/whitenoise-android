package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingForwardRequest
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.mediaReferencesFor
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
    val eligibility: @Composable (MediaViewerPage) -> ForwardEligibility?,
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
    val nativeCache = rememberMediaViewerForwardNativeCache(controller)

    /** Resolves the live timeline item for [page] only while the viewer owner still matches [controller]. */
    fun liveItemFor(page: MediaViewerPage): TimelineMessage? {
        val current =
            attached &&
                owner.matchesPageSource(page, controller) &&
                appState.activeAccountRef == owner.accountRef &&
                appState.runtimeGeneration == owner.runtimeGeneration &&
                controller.group.groupIdHex == owner.conversationId
        return controller
            .takeIf { current && !it.group.pendingConfirmation }
            ?.timeline
            ?.firstOrNull { it.record.messageIdHex == page.messageIdHex }
    }

    /** Evaluates forward eligibility for [page] against explicit [cachedIndices] without triggering side effects. */
    fun eligibilityWithCache(
        page: MediaViewerPage,
        item: TimelineMessage,
        atSeconds: ULong,
        cachedIndices: Set<Int>,
    ): ForwardEligibility? {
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
            cachedIndices,
            atSeconds,
            controller.editsByTarget[page.messageIdHex]?.latestText,
        )
    }

    /** Pure eligibility lookup using the live cache revision and settled native probe verdicts. */
    fun liveEligibilityFor(
        page: MediaViewerPage,
        atSeconds: ULong,
    ): ForwardEligibility? {
        val item = liveItemFor(page) ?: return null
        val cached =
            nativeCache.cachedIndicesFor(
                messageIdHex = item.record.messageIdHex,
                candidateIndices = controller.forwardLocalCandidateIndices(item),
                accountRef = appState.activeAccountRef,
                runtimeGeneration = appState.runtimeGeneration,
                revision = appState.mediaCacheRevision.value,
            )
        return eligibilityWithCache(page, item, atSeconds, cached)
    }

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
    val activePage = requestedPage
    val activeItem = activePage?.let(::liveItemFor)
    val composedRevision = if (request != null) mediaCacheRevision.value else 0L
    val liveRevision = appState.mediaCacheRevision.value.coerceAtLeast(composedRevision)
    MediaViewerForwardRequestHost(
        appState = appState,
        owner = owner,
        activeRequest = request,
        requestedItem = activeItem,
        settledEligibility = activePage?.let { liveEligibilityFor(it, nowSeconds) },
        prospectiveEligibility =
            if (activePage != null && activeItem != null) {
                eligibilityWithCache(
                    activePage,
                    activeItem,
                    nowSeconds,
                    controller.forwardLocalCandidateIndices(activeItem).toSet(),
                )
            } else {
                null
            },
        nativeCache = nativeCache,
        revision = liveRevision,
        onDiscard = {
            request = null
            requestedPage = null
        },
    )
    return MediaViewerForwardActions(
        eligibility = { page ->
            if (request != null) {
                null
            } else {
                val revision = mediaCacheRevision.value
                val item = liveItemFor(page)
                nativeCache.ObserveProbe(item, appState.activeAccountRef, appState.runtimeGeneration, revision)
                liveEligibilityFor(page, nowSeconds)
            }
        },
        forward = { page ->
            val atSeconds = (System.currentTimeMillis().coerceAtLeast(0L) / 1_000L).toULong()
            val payload = (liveEligibilityFor(page, atSeconds) as? ForwardEligibility.Eligible)?.payload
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
