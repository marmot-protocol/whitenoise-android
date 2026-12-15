@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.ui.conversation.media.MAX_VISIBLE_GALLERY_FRAMES
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCacheRead
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardSnapshots
import dev.ipf.whitenoise.android.ui.conversation.nostr.mayNameNostrEventCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Page order is a transport detail, so the first-page warms rank by the timeline key instead, and a wrong-direction or
 * unsorted page cannot silently warm the oldest rows.
 */
internal val NEWEST_TIMELINE_RECORD_FIRST: Comparator<TimelineMessageRecordFfi> =
    compareByDescending<TimelineMessageRecordFfi> { it.timelineAt }.thenByDescending { it.messageIdHex }

/** Newest visible sender metadata worth delaying the route for. */
internal fun initialPresentationProfileSenders(
    records: List<TimelineMessageRecordFfi>,
    maxProfiles: Int = INITIAL_PRESENTATION_PROFILE_LIMIT,
): List<String> {
    if (maxProfiles <= 0) return emptyList()
    val senders = linkedSetOf<String>()
    for (record in records.sortedWith(NEWEST_TIMELINE_RECORD_FIRST)) {
        if (record.sender.isNotBlank()) senders += record.sender
        record.replyPreview
            ?.sender
            ?.takeIf(String::isNotBlank)
            ?.let(senders::add)
        if (senders.size >= maxProfiles) break
    }
    return senders.take(maxProfiles)
}

/** One still image on a conversation's first page whose persisted display thumbnail is read before the route opens. */
internal data class InitialThumbnailTarget(
    val messageIdHex: String,
    val attachmentIndex: Int,
    val reference: MediaAttachmentReferenceFfi,
)

/**
 * The local presentation a conversation's first page warms before the route shows it: sender profiles, the newest
 * images' persisted display thumbnails, and the messages whose public event cards should restore from MDK's cache on
 * their first frame (#2238).
 *
 * [hydratedRecords] is the page's in-flight Markdown hydration, when it has one. The card warm reads references from
 * its parsed records instead of parsing the same messages a second time.
 */
internal data class InitialPresentationWarmWork(
    val senders: List<String>,
    val eventCardRecords: List<TimelineMessageRecordFfi> = emptyList(),
    val hydratedRecords: Deferred<List<TimelineMessageRecordFfi>>? = null,
    val displayThumbnails: List<InitialThumbnailTarget> = emptyList(),
) {
    /** True when the short-budget half has sender profiles or display thumbnails to warm. */
    val hasQuickWork: Boolean get() = senders.isNotEmpty() || displayThumbnails.isNotEmpty()

    /** True when there is nothing to warm, so readiness need not wait. */
    fun isEmpty(): Boolean = !hasQuickWork && eventCardRecords.isEmpty()
}

/**
 * Owns the bounded local-presentation barrier for a conversation's first visible page.
 *
 * Sender profiles and event cards warm side by side under separate budgets, both measured from the first page and
 * never restarted by a later one. Profiles keep the short [profileBudgetMillis]: an unwarmed name only fills in late.
 * The newest images' display thumbnails share that short budget, so they never lengthen the open: a thumbnail read in
 * time is in memory when its bubble first composes, and one that is not loads in the bubble as before.
 * A page that names event cards also waits for their cache read, up to [eventCardBudgetMillis], because an unwarmed
 * card would start as Loading and then grow under the reader (#2238). The controller keeps such a page unpublished
 * until [onReady], so its rows compose with their cards in place whichever path opened the conversation. Expiring the
 * profile budget never cancels the card warm. A newer authoritative page supersedes the older jobs, so stale work
 * can never release navigation for content that is no longer current.
 */
internal class ConversationInitialPresentationWarmCoordinator(
    private val scope: CoroutineScope,
    private val warmProfiles: suspend (List<String>) -> Unit,
    private val warmEventCards: suspend (InitialPresentationWarmWork) -> Unit,
    private val onReady: () -> Unit,
    private val warmDisplayThumbnails: suspend (List<InitialThumbnailTarget>) -> Unit = {},
    private val profileBudgetMillis: Long = INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS,
    private val eventCardBudgetMillis: Long = INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS,
) {
    private val preparations = StalenessGuard()
    private var profileJob: Job? = null
    private var eventCardJob: Job? = null
    private var profileDeadline: Job? = null
    private var eventCardDeadline: Job? = null
    private var profileBudgetSpent = false
    private var profilesSettled = true
    private var eventCardsSettled = true
    private var ready = false

    // Completes once onReady has run, or when [scope] ends, since no warm or deadline is left then to run it.
    private val readiness =
        CompletableDeferred<Unit>().also { done ->
            scope.coroutineContext[Job]?.invokeOnCompletion { done.complete(Unit) }
        }

    /** Publishes readiness once and cancels every active warm and deadline. */
    private fun markReady() {
        if (ready) return
        ready = true
        listOf(profileJob, eventCardJob, profileDeadline, eventCardDeadline).forEach { it?.cancel() }
        onReady()
        // Only after onReady, so a caller resumed by it already sees what readiness published.
        readiness.complete(Unit)
    }

    /**
     * Suspends until readiness is published. Once a page is prepared, its budgets bound that wait, and it also ends
     * with [scope], which takes every warm and deadline that could publish readiness with it.
     */
    suspend fun awaitReady() {
        readiness.await()
    }

    /** Publishes readiness once both halves of the current page have settled or run out of budget. */
    private fun markReadyWhenSettled() {
        if (profilesSettled && eventCardsSettled) markReady()
    }

    /** Replaces the pending warm and admits readiness only for the newest page. */
    fun prepare(work: InitialPresentationWarmWork) {
        if (ready) return
        val token = preparations.advance()
        profileJob?.cancel()
        eventCardJob?.cancel()
        if (work.isEmpty()) {
            markReady()
            return
        }
        profilesSettled = !work.hasQuickWork || profileBudgetSpent
        eventCardsSettled = work.eventCardRecords.isEmpty()
        profileJob =
            if (profilesSettled) null else launchWarm(token, { warmQuickPresentation(work) }) { profilesSettled = true }
        eventCardJob =
            if (eventCardsSettled) null else launchWarm(token, { warmEventCards(work) }) { eventCardsSettled = true }
        startDeadlines(eventCardsPending = !eventCardsSettled)
        markReadyWhenSettled()
    }

    /**
     * Warms the short-budget half: sender profiles and display thumbnails side by side. The thumbnail reads start
     * first, since they suspend at once on their IO hop. A failed thumbnail read never cancels the profile warm.
     */
    private suspend fun warmQuickPresentation(work: InitialPresentationWarmWork) =
        coroutineScope {
            if (work.displayThumbnails.isNotEmpty()) {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    runCatchingCancellable { warmDisplayThumbnails(work.displayThumbnails) }
                }
            }
            if (work.senders.isNotEmpty()) warmProfiles(work.senders)
        }

    /** Starts each budget once, on the first page that needs it, so later pages cannot extend it. */
    private fun startDeadlines(eventCardsPending: Boolean) {
        if (profileDeadline == null) {
            profileDeadline =
                scope.launch {
                    delay(profileBudgetMillis.coerceAtLeast(1L))
                    profileBudgetSpent = true
                    profileJob?.cancel()
                    profilesSettled = true
                    markReadyWhenSettled()
                }
        }
        if (eventCardsPending && eventCardDeadline == null) {
            eventCardDeadline =
                scope.launch {
                    delay(eventCardBudgetMillis.coerceAtLeast(1L))
                    // Bounded: a cold cache that still has not answered must not hold the route forever.
                    markReady()
                }
        }
    }

    /** Runs one optional warm, then reports it settled only while [token]'s page is still current. */
    private fun launchWarm(
        token: Long,
        warm: suspend () -> Unit,
        onSettled: () -> Unit,
    ): Job =
        scope.launch {
            runCatchingCancellable {
                warm()
            }
            preparations.runIfCurrent(token) {
                onSettled()
                markReadyWhenSettled()
            }
        }
}

/**
 * Reads MDK's cached cards for the first page into [snapshots] and returns how many references it read.
 *
 * Records are taken from the page's Markdown hydration when one is in flight, so the warm reuses that parse rather
 * than repeating it. A record that still has no parsed content names no card here, and its own resolver reads it.
 */
internal suspend fun warmInitialEventCardSnapshots(
    work: InitialPresentationWarmWork,
    snapshots: NostrEventCardSnapshots,
    readCached: NostrEventCacheRead,
): Int {
    val hydrated =
        work.hydratedRecords
            ?.await()
            .orEmpty()
            .associateBy(TimelineMessageRecordFfi::messageIdHex)
    val records = work.eventCardRecords.map { record -> hydrated[record.messageIdHex] ?: record }
    return snapshots.warm(records, readCached = readCached)
}

internal const val INITIAL_PRESENTATION_PROFILE_WARM_BUDGET_MILLIS = 100L

/**
 * How long a first page that names event cards may stay unpublished for their cached state, and how much longer
 * than usual a chat-list tap may wait for it.
 *
 * The read is cache-only and never touches the network. Its one slow case is the first native read after a cold
 * start, which opens the account's encrypted cache and waits for the page's Markdown hydration. That can take several
 * hundred milliseconds on a cold device, far beyond the profile budget, while a warm reopen settles in a few. One
 * second covers the cold case and keeps the worst tap-to-route delay at the point where a tap still reads as
 * answered. Past it the page publishes anyway and each card resolves itself.
 */
internal const val INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS = 1_000L
private const val INITIAL_PRESENTATION_PROFILE_LIMIT = 12

/**
 * How long a later page waits for its cached event cards before it is applied — the first page's card budget, so no
 * page waits longer for a card than an open does. A warm read settles in a few milliseconds, a cold one in tens.
 */
internal const val LATER_PAGE_EVENT_CARD_WARM_BUDGET_MILLIS = INITIAL_PRESENTATION_EVENT_CARD_WARM_BUDGET_MILLIS

/** Builds this controller's construction-time timeline seed using already-warm L1 thumbnail dimensions. */
internal fun ConversationController.buildInitialTimeline(
    preview: ChatListMessagePreviewFfi?,
    initialGroup: AppGroupRecordFfi,
    initialInviteConfirmationUnresolved: Boolean,
): List<TimelineMessage> =
    initialConversationTimeline(
        preview = preview,
        accountIdHex = conversationAccountIdHex,
        groupIdHex = initialGroup.groupIdHex,
        pendingConfirmation = group.pendingConfirmation || initialInviteConfirmationUnresolved,
        optimisticMessages = optimisticMessages.values,
        hiddenMessageIds = appState.hiddenMessageIdsInGroup(conversationAccountRef, initialGroup.groupIdHex),
        cachedThumbnailDimensions = { messageIdHex, attachmentIndex ->
            conversationAccountRef?.let { account ->
                appState
                    .cachedMediaThumbnailEntry(
                        mediaCacheKey(account, initialGroup.groupIdHex, messageIdHex, attachmentIndex),
                        requestedMaxEdgePx = 0,
                    )?.bitmap
                    ?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                    ?.let { it.width to it.height }
            }
        },
    )

/**
 * Builds the short-lived timeline shown while the authoritative MDK page opens.
 *
 * The chat-list projection carries less data than a full timeline row, so only
 * undeleted, non-expired kind-9 plain-text or photo previews are seeded. Photo
 * seeds reuse already-cached L1 thumbnail dimensions when present and never
 * start network transfers or open the viewer before MDK's authoritative page
 * replaces them. A preview naming an event card stays out so its card never
 * paints unwarmed (#2238). A preview this device hid with "Delete for me"
 * stays out, matching the authoritative page. Full optimistic rows take
 * precedence when the chat-list preview points at the same message.
 */
@Suppress("LongParameterList")
internal fun initialConversationTimeline(
    preview: ChatListMessagePreviewFfi?,
    groupIdHex: String,
    pendingConfirmation: Boolean,
    optimisticMessages: Collection<TimelineMessage>,
    accountIdHex: String? = null,
    hiddenMessageIds: Set<String> = emptySet(),
    nowSeconds: ULong = currentUnixSeconds(),
    cachedThumbnailDimensions: (messageIdHex: String, attachmentIndex: Int) -> Pair<Int, Int>? = { _, _ -> null },
): List<TimelineMessage> {
    if (pendingConfirmation) return emptyList()
    val byMessageId = linkedMapOf<String, TimelineMessage>()
    optimisticMessages.forEach { message ->
        val messageId = message.record.messageIdHex.lowercase()
        if (messageId.isNotBlank()) byMessageId[messageId] = message
    }
    preview
        ?.takeUnless { hiddenMessageIds.containsMessageId(it.messageIdHex) }
        ?.toInitialTimelineMessage(groupIdHex, accountIdHex, nowSeconds, cachedThumbnailDimensions)
        ?.let { seed -> byMessageId.putIfAbsent(seed.record.messageIdHex.lowercase(), seed) }
    return byMessageId.values.sortedWith(::compareTimelineMessages)
}

/** True when [messageIdHex] is in this device's "Delete for me" set, whose IDs may differ in hex case. */
internal fun Set<String>.containsMessageId(messageIdHex: String): Boolean = any { messageIdHex.equals(it, true) }

/** True when a failed first-page load must discard the seed because no authoritative page was published. */
internal fun shouldDiscardInitialTimelineSeedForFailure(published: Boolean): Boolean = !published

/** Real OpenMLS group IDs are typically 16 bytes (32 hex chars), up to MDK's 1024-byte ceiling. */
internal fun isValidMlsGroupIdHex(groupIdHex: String): Boolean =
    groupIdHex.length in 2..MAX_MLS_GROUP_ID_HEX_CHARS &&
        groupIdHex.length % 2 == 0 &&
        groupIdHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** True for a preview of one or more photos. */
private fun ChatListMessagePreviewFfi.isRenderablePhotoPreview(): Boolean {
    val photo = attachmentKind == ChatListAttachmentKindFfi.PHOTO
    return photo && attachmentCount >= 1u
}

/** True for a non-blank preview without attachments. */
private fun ChatListMessagePreviewFfi.isRenderablePlainTextPreview(): Boolean {
    val noAttachments = attachmentKind == null && attachmentCount == 0u
    return noAttachments && plaintext.isNotBlank()
}

/** True when this preview is a well-formed, live kind-9 text or photo message safe to show before MDK answers. */
private fun ChatListMessagePreviewFfi.isRenderableInitialSeed(
    groupIdHex: String,
    nowSeconds: ULong,
): Boolean =
    ConversationController.HEX_MESSAGE_ID.matches(messageIdHex) &&
        isValidMlsGroupIdHex(groupIdHex) &&
        ConversationController.HEX_MESSAGE_ID.matches(sender) &&
        !deleted &&
        !previewExpired(nowSeconds) &&
        kind == CHAT_MESSAGE_KIND &&
        // A seeded card would start as Loading before the first page warms it, so such a preview waits for the page.
        !mayNameNostrEventCard(plaintext) &&
        !contentTokens.truncated &&
        (isRenderablePlainTextPreview() || isRenderablePhotoPreview())

/** Maps a chat-list delivery state to the seed's display status, or null when the row must wait for MDK. */
private fun initialSeedStatus(deliveryState: ChatListMessageDeliveryStateFfi): MessageStatus? =
    when (deliveryState) {
        ChatListMessageDeliveryStateFfi.NOT_APPLICABLE -> MessageStatus.Received
        ChatListMessageDeliveryStateFfi.DELIVERED -> MessageStatus.Sent
        // Pending has a truthful display-only state and needs no retry
        // metadata. Keeping it eligible matters for offline conversations,
        // where it is often the only safe first-frame preview.
        ChatListMessageDeliveryStateFfi.PENDING -> MessageStatus.Pending
        // Failed rows expose a retry action which requires the complete
        // optimistic/projected record, not this display-shaped preview.
        ChatListMessageDeliveryStateFfi.FAILED -> null
    }

/** Seeds a first-frame timeline message from a chat-list preview, or returns null when it cannot be rendered. */
private fun ChatListMessagePreviewFfi.toInitialTimelineMessage(
    groupIdHex: String,
    accountIdHex: String?,
    nowSeconds: ULong,
    cachedThumbnailDimensions: (messageIdHex: String, attachmentIndex: Int) -> Pair<Int, Int>?,
): TimelineMessage? {
    val status = initialSeedStatus(deliveryState)
    if (status == null || !isRenderableInitialSeed(groupIdHex, nowSeconds)) return null
    val record =
        AppMessageRecordFfi(
            invalidated = false,
            messageIdHex = messageIdHex,
            direction = if (deliveryState == ChatListMessageDeliveryStateFfi.NOT_APPLICABLE) "received" else "sent",
            groupIdHex = groupIdHex,
            sender = sender,
            plaintext = plaintext,
            contentTokens = contentTokens,
            kind = kind,
            tags = emptyList(),
            sourceEpoch = null,
            retentionSeconds = retentionSeconds,
            retentionExpiresAt = retentionExpiresAt,
            recordedAt = timelineAt,
            receivedAt = timelineAt,
            sticker = sticker,
        )
    val seedVisualMedia =
        if (isRenderablePhotoPreview()) {
            val count = attachmentCount.toInt().coerceIn(1, MAX_SEEDED_PHOTO_ATTACHMENTS)
            List(count) { index ->
                val dims =
                    if (index < MAX_VISIBLE_GALLERY_FRAMES) {
                        cachedThumbnailDimensions(messageIdHex, index)
                    } else {
                        null
                    }
                MediaAttachmentReferenceFfi(
                    locators = emptyList(),
                    ciphertextSha256 = "",
                    plaintextSha256 = "",
                    nonceHex = "",
                    fileName = "",
                    mediaType = SEED_PHOTO_MEDIA_TYPE,
                    version = EncryptedMediaVersionFfi.V1,
                    sourceEpoch = 0uL,
                    dim = dims?.let { "${it.first}x${it.second}" },
                    thumbhash = null,
                )
            }
        } else {
            emptyList()
        }
    val sibling = status == MessageStatus.Received && sender.equals(accountIdHex, ignoreCase = true)
    return TimelineMessage(
        id = "msg:$messageIdHex",
        record = record,
        status = if (sibling) MessageStatus.Sent else status,
        fromOtherOwnDevice = sibling,
        isInitialSeed = true,
        seedVisualMedia = seedVisualMedia,
    )
}

/** Nostr kind of a chat message. */
private const val CHAT_MESSAGE_KIND = 9uL

/** Upper bound on a hex-encoded MLS group id (MDK allows 1024 bytes). */
private const val MAX_MLS_GROUP_ID_HEX_CHARS = 2048

/** Most photo frames a seed row carries. */
private const val MAX_SEEDED_PHOTO_ATTACHMENTS = 64

/** Placeholder media type for seeded photo references. */
private const val SEED_PHOTO_MEDIA_TYPE = "image/jpeg"
