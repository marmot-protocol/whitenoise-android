package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Attachment observation and opening for one immutable account/group binding.
 *
 * The coordinator owns only UI waiters and presentation state. Download admission, transfer work,
 * retry and explicit native cancellation retain their existing app/native owners. Disposing this
 * observer scope cannot cancel an MDK-accepted operation, even before its acknowledgement arrives.
 */
@Suppress("TooManyFunctions") // Cohesive adapters for one attachment presentation owner.
internal class ConversationAttachmentPresentation(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val groupIdHex: String,
    private val sourceMessageId: (String) -> String?,
    private val allowAutomaticNetwork: () -> Boolean = { true },
    private val automaticNetworkHold: (String) -> AutomaticAttachmentHold? = {
        if (allowAutomaticNetwork()) null else AutomaticAttachmentHold.PendingInvite
    },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val transfers = AttachmentTransferCoordinator(scope)

    /** Releases UI waiters; explicit native cancellation is a separate user action. */
    fun dispose() = scope.cancel()

    /** Cache identity is fixed to the account/group captured when this controller was constructed. */
    fun mediaCacheKey(
        account: String,
        messageIdHex: String,
        attachmentIndex: Int,
    ): String = mediaCacheKey(account, groupIdHex, messageIdHex, attachmentIndex)

    /** Preserves native source identity instead of guessing from the displayed row id. */
    private fun attachmentRequest(
        account: String,
        messageIdHex: String,
        attachmentIndex: Int,
    ): AttachmentTransferRequest =
        AttachmentTransferRequest(
            account,
            groupIdHex,
            messageIdHex,
            attachmentIndex,
            sourceMessageId(messageIdHex),
        )

    /**
     * Yes/no probe: are the decrypted bytes for [messageIdHex] /
     * [attachmentIndex] already resident in either cache tier? Lets a file
     * bubble decide whether to surface the download chevron without firing
     * an FFI hop. Strictly peek — never schedules a download or seeds the
     * cache. Returns false when there's no active account.
     */
    fun hasCachedAttachment(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val account = accountRef ?: return false
        val cacheKey = mediaCacheKey(account, messageIdHex, attachmentIndex)
        return appState.cachedMediaPlaintext(cacheKey) != null || appState.diskMediaCache.contains(cacheKey)
    }

    /** Resolve a cold disk-index state without performing main-thread I/O. */
    suspend fun hasCachedAttachmentAfterHydration(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val account = accountRef ?: return false
        return appState.hasCachedAttachmentAfterHydration(
            attachmentRequest(account, messageIdHex, attachmentIndex),
        )
    }

    /** Observable presentation state owned outside the attachment composable. */
    fun attachmentTransferState(
        messageIdHex: String,
        attachmentIndex: Int,
        initiallyAvailable: Boolean,
    ): StateFlow<AttachmentTransferState> =
        transfers.acquireState(
            key = attachmentTransferSlotKey(messageIdHex, attachmentIndex),
            initiallyAvailable = initiallyAvailable,
        )

    /** Release presentation state when its attachment composable leaves composition. */
    fun releaseAttachmentTransferState(
        messageIdHex: String,
        attachmentIndex: Int,
    ) {
        transfers.releaseState(attachmentTransferSlotKey(messageIdHex, attachmentIndex))
    }

    /** Suspends until this attachment, rather than any process-wide cache key, becomes available. */
    suspend fun awaitNextAttachmentAvailability(
        messageIdHex: String,
        attachmentIndex: Int,
    ) {
        transfers.awaitNextAvailability(attachmentTransferSlotKey(messageIdHex, attachmentIndex))
    }

    /**
     * Request one controller-owned transfer. Auto-download and tap-to-open
     * callers receive the same [Deferred], while truthful post-load probing
     * decides whether the result survived in either local cache tier. A tap
     * that joins a running automatic transfer escalates it, so MDK is asked
     * for the attachment explicitly (#4901).
     */
    fun requestAttachmentTransfer(
        messageIdHex: String,
        attachmentIndex: Int,
        reference: MediaAttachmentReferenceFfi,
        retainedPlaintext: ByteArray? = null,
        priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Interactive,
    ): Deferred<ByteArray> {
        val account = accountRef
        val key = attachmentTransferSlotKey(messageIdHex, attachmentIndex)
        val canEnqueueDurable = retainedPlaintext == null && reference.sourceEpoch != 0uL && account != null
        val automaticAllowed =
            priority != AttachmentDownloadPriority.Automatic || automaticNetworkHold(messageIdHex) == null
        if (canEnqueueDurable && automaticAllowed) {
            appState.enqueueAttachmentDownload(
                attachmentRequest(account, messageIdHex, attachmentIndex),
                priority,
            )
            val running = priority == AttachmentDownloadPriority.Interactive && transfers.markTapped(key)
            if (running) promoteRunningDownload(account, messageIdHex, attachmentIndex)
        }
        return transfers.request(
            key = key,
            load = {
                retainedPlaintext
                    ?: downloadAttachment(messageIdHex, attachmentIndex, reference, priority) {
                        transfers.isTapped(key)
                    }
            },
            availableAfterLoad = {
                retainedPlaintext != null ||
                    hasCachedAttachmentAfterHydration(messageIdHex, attachmentIndex)
            },
        )
    }

    /**
     * A tap on an attachment whose download already runs, as an automatic one, asks MDK for it explicitly; joining
     * the running transfer alone would leave the automatic request, which MDK can refuse or pause (#4901). It runs on
     * the app's scope, so it survives leaving the chat, and its native request runs in the attachment's Cancel/Retry
     * lane, so a Cancel either drops it or waits for it. A transfer still probing its caches acquires as the tap's.
     */
    private fun promoteRunningDownload(
        account: String,
        messageIdHex: String,
        attachmentIndex: Int,
    ) {
        val cacheKey = mediaCacheKey(account, messageIdHex, attachmentIndex)
        if (!appState.hasActiveAttachmentAcquisition(cacheKey)) return
        val request = attachmentRequest(account, messageIdHex, attachmentIndex)
        // Taken at the tap, so a Cancel made after it drops the tap's request too.
        val ticket = appState.attachmentUserActions.ticket()
        appState.launchMutation {
            appState.promoteActiveAttachmentAcquisition(
                cacheKey,
                request,
                AttachmentDownloadPriority.Interactive,
                AttachmentDemandIntent.Join,
                ticket,
            )
        }
    }

    /**
     * Records a durable, interactive download of a visible attachment that is not yet on the device. The intent keeps
     * the in-place download armed across rotation and process recreation and is retired once the bytes are ready. It
     * is stored apart from open intents, so no open dispatcher can claim it: a download never opens what it fetched.
     */
    fun requestAttachmentDownload(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val account = accountRef ?: return false
        return appState.attachmentOpens.requestDownload(attachmentRequest(account, messageIdHex, attachmentIndex))
    }

    /** Whether an in-place download of this attachment is still armed. */
    fun hasAttachmentDownloadIntent(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val request = attachmentOpenRequest(messageIdHex, attachmentIndex) ?: return false
        return appState.attachmentOpens.hasDownloadIntent(request)
    }

    /** Retires an in-place download once its bytes are ready, without opening anything. */
    suspend fun consumeAttachmentDownloadIntent(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val request = attachmentOpenRequest(messageIdHex, attachmentIndex) ?: return false
        return appState.attachmentOpens.consumeDownload(request)
    }

    /** Captures a visible open request through the app-owned delivery coordinator. */
    fun requestAttachmentOpen(
        messageIdHex: String,
        attachmentIndex: Int,
    ): Boolean {
        val account = accountRef ?: return false
        return appState.attachmentOpens.requestOpen(
            attachmentRequest(account, messageIdHex, attachmentIndex),
        )
    }

    /** Finds the current visible destination for this exact attachment identity. */
    fun attachmentOpenRequest(
        messageIdHex: String,
        attachmentIndex: Int,
    ): AttachmentOpenRequest? {
        val account = accountRef ?: return null
        return appState.attachmentOpens.openRequest(
            attachmentRequest(account, messageIdHex, attachmentIndex),
        )
    }

    /** Upgrade an optimistic imeta fallback before download/save uses its epoch. */
    suspend fun authoritativeAttachmentReference(
        messageIdHex: String,
        attachmentIndex: Int,
        fallback: MediaAttachmentReferenceFfi,
    ): MediaAttachmentReferenceFfi {
        if (fallback.sourceEpoch != 0uL) return fallback
        val account = accountRef ?: error("no active account")
        val request = attachmentRequest(account, messageIdHex, attachmentIndex)
        repeat(ATTACHMENT_REFERENCE_RESOLVE_ATTEMPTS) { attempt ->
            appState
                .resolveAttachmentReference(request)
                ?.takeIf { it.sourceEpoch != 0uL }
                ?.let { return it }
            if (attempt < ATTACHMENT_REFERENCE_RESOLVE_ATTEMPTS - 1) {
                delay(ATTACHMENT_REFERENCE_RESOLVE_BACKOFF_MILLIS)
            }
        }
        throw AttachmentReferenceNotReadyException()
    }

    /**
     * Resolves one attachment's plaintext as an array of at most [maxBytes], which defaults to the presentation
     * budget so a preview cannot allocate an unbounded array, explicit Save and Share name their own budget.
     * Retained reads do not start transfer jobs; a miss persists interactive work before acquisition begins.
     */
    suspend fun downloadAttachment(
        messageIdHex: String,
        attachmentIndex: Int,
        reference: MediaAttachmentReferenceFfi,
        priority: AttachmentDownloadPriority,
        maxBytes: Long = ATTACHMENT_PRESENTATION_MAX_BYTES,
        tapped: () -> Boolean = { false },
    ): ByteArray {
        val account = accountRef ?: error("no active account")
        val request = attachmentRequest(account, messageIdHex, attachmentIndex)
        // A tap that joins this load while it probes the caches makes the acquisition the tap's own.
        return withContext(AttachmentTapSignal(tapped)) {
            appState.downloadAttachmentPlaintext(
                request = request,
                reference = reference,
                priority = priority,
                maxBytes = maxBytes,
                automaticNetworkHold = { automaticNetworkHold(messageIdHex) },
                onCacheMiss = {
                    if (priority == AttachmentDownloadPriority.Interactive) {
                        appState.enqueueAttachmentDownload(request, priority)
                    }
                },
            )
        }
    }

    /** Decoded thumbnail for [messageIdHex] if one is cached (renders with no
     *  spinner). Null when unanchored or not yet decoded. */
    fun thumbnailFor(
        messageIdHex: String,
        attachmentIndex: Int,
    ): android.graphics.Bitmap? {
        val account = accountRef ?: return null
        return appState.cachedMediaThumbnail(mediaCacheKey(account, messageIdHex, attachmentIndex))
    }

    /** Holds only the cache identity currently displayed by a kept card; no acquisition is admitted. */
    fun retainThumbnail(
        messageIdHex: String,
        attachmentIndex: Int,
    ): AutoCloseable? {
        val account = accountRef ?: return null
        return appState.retainMediaThumbnail(mediaCacheKey(account, messageIdHex, attachmentIndex))
    }

    /** Returns pixels with their decode ceiling under the same immutable account/group/attachment identity. */
    fun thumbnailEntryFor(
        messageIdHex: String,
        attachmentIndex: Int,
        requestedMaxEdgePx: Int,
    ): dev.ipf.whitenoise.android.media.MediaThumbnail? {
        val account = accountRef ?: return null
        return appState.cachedMediaThumbnailEntry(
            mediaCacheKey(account, messageIdHex, attachmentIndex),
            requestedMaxEdgePx,
        )
    }

    /** Cache a decoded thumbnail so re-renders / re-entry skip the decode. */
    fun cacheThumbnail(
        messageIdHex: String,
        attachmentIndex: Int,
        bitmap: android.graphics.Bitmap,
        maxEdgePx: Int,
    ) {
        val account = accountRef ?: return
        appState.cacheMediaThumbnail(mediaCacheKey(account, messageIdHex, attachmentIndex), bitmap, maxEdgePx)
    }

    private companion object {
        const val ATTACHMENT_REFERENCE_RESOLVE_ATTEMPTS = 3
        const val ATTACHMENT_REFERENCE_RESOLVE_BACKOFF_MILLIS = 150L
    }
}

/**
 * Conversation-scoped intent for the two-stage jump button. This is transient
 * UI state: only a stable message id is retained, never message content.
 */
internal data class ConversationUnreadJumpState(
    val pendingMessageId: String? = null,
    val unreadStackActive: Boolean = false,
    val initialized: Boolean = false,
) {
    /** Retire this stack without allowing a later arrival to retarget it. */
    fun suppressCurrentStack(): ConversationUnreadJumpState =
        copy(
            pendingMessageId = null,
            unreadStackActive = true,
            initialized = true,
        )
}

/**
 * Freezes the first received, non-derived row when an off-tail unread stack
 * begins. Once consumed or invalidated, that stack cannot capture a new target
 * until its unread count returns to zero.
 */
@Suppress("ReturnCount") // Guard clauses make each state-machine terminal condition explicit.
internal fun reconcileConversationUnreadJump(
    current: ConversationUnreadJumpState,
    timeline: List<TimelineMessage>,
    readAnchorMessageId: String?,
    unreadCount: Int,
    nearBottom: Boolean,
): ConversationUnreadJumpState {
    if (unreadCount <= 0) {
        return ConversationUnreadJumpState(initialized = true)
    }
    if (!current.initialized) {
        // Entry unread is owned by the initial-anchor flow. Seed it as an
        // already-active stack so opening a chat does not create a new target.
        return ConversationUnreadJumpState(
            unreadStackActive = true,
            initialized = true,
        )
    }
    if (nearBottom) return current.suppressCurrentStack()

    val pending = current.pendingMessageId
    if (pending != null) {
        val stillResolvable =
            timeline.any { message ->
                message.record.messageIdHex == pending && message.isUnreadJumpDestination()
            }
        return if (stillResolvable) current else current.suppressCurrentStack()
    }
    if (current.unreadStackActive) return current

    val anchorIndex =
        when {
            readAnchorMessageId == null -> -1
            else -> timeline.indexOfFirst { it.record.messageIdHex == readAnchorMessageId }
        }
    val candidate =
        if (readAnchorMessageId != null && anchorIndex < 0) {
            null
        } else {
            timeline
                .asSequence()
                .drop(anchorIndex + 1)
                .firstOrNull(TimelineMessage::isUnreadJumpDestination)
                ?.record
                ?.messageIdHex
                ?.takeIf(String::isNotBlank)
        }
    return ConversationUnreadJumpState(
        pendingMessageId = candidate,
        unreadStackActive = true,
        initialized = true,
    )
}

private fun TimelineMessage.isUnreadJumpDestination(): Boolean =
    isUnreadEligible() &&
        record.messageIdHex.isNotBlank()

internal enum class AccountUnreadFreshness {
    CONFIRMED,
    UNKNOWN,
}

/**
 * One account's latest unread evidence.
 *
 * [unreadCount] is retained while a refresh is unknown so a transient partial
 * result does not manufacture a false zero. UI consumers must use
 * [confirmedUnreadCount] and [showsUnreadDot], which never present that retained
 * value as current. A nullable [hasManualUnread] means the row projection has
 * not established the manual-attention bit yet.
 */
internal data class AccountUnreadValue(
    val unreadCount: ULong,
    val freshness: AccountUnreadFreshness,
    val hasManualUnread: Boolean?,
)

internal fun AccountUnreadValue?.confirmedUnreadCount(): ULong =
    if (this?.freshness == AccountUnreadFreshness.CONFIRMED) {
        unreadCount
    } else {
        0uL
    }

internal fun AccountUnreadValue?.showsUnreadDot(): Boolean =
    confirmedUnreadCount() > 0uL ||
        this?.hasManualUnread == true

/**
 * Seed per-account values from Marmot's cheap, best-effort aggregate.
 *
 * A missing account row is explicitly unknown, not an assertion that its old
 * value is still current. The retained count remains available for a later
 * authoritative merge, while presentation stays quiet until that evidence
 * arrives.
 */
internal fun rawAccountUnreadValues(
    accounts: Iterable<AccountSummaryFfi>,
    rawCountsByAccountId: Map<String, ULong>?,
    previous: Map<String, AccountUnreadValue> = emptyMap(),
): Map<String, AccountUnreadValue> =
    accounts.associate { account ->
        val previousValue = previous[account.label]
        val hasFreshValue = rawCountsByAccountId?.containsKey(account.accountIdHex) == true
        account.label to
            if (hasFreshValue) {
                AccountUnreadValue(
                    unreadCount = checkNotNull(rawCountsByAccountId).getValue(account.accountIdHex),
                    freshness = AccountUnreadFreshness.CONFIRMED,
                    hasManualUnread = previousValue?.hasManualUnread,
                )
            } else {
                AccountUnreadValue(
                    unreadCount = previousValue?.unreadCount ?: 0uL,
                    freshness = AccountUnreadFreshness.UNKNOWN,
                    hasManualUnread = previousValue?.hasManualUnread,
                )
            }
    }

internal fun accountUnreadValueAfterRefresh(
    rawCount: ULong?,
    previous: AccountUnreadValue?,
    exactUnreadCount: ULong?,
    exactHasManualUnread: Boolean?,
): AccountUnreadValue =
    when {
        exactUnreadCount != null ->
            AccountUnreadValue(
                unreadCount = exactUnreadCount,
                freshness = AccountUnreadFreshness.CONFIRMED,
                hasManualUnread = exactHasManualUnread,
            )

        rawCount != null ->
            AccountUnreadValue(
                unreadCount = rawCount,
                freshness = AccountUnreadFreshness.CONFIRMED,
                hasManualUnread = previous?.hasManualUnread,
            )

        else ->
            AccountUnreadValue(
                unreadCount = previous?.unreadCount ?: 0uL,
                freshness = AccountUnreadFreshness.UNKNOWN,
                hasManualUnread = previous?.hasManualUnread,
            )
    }

internal fun accountUnreadValueFromRows(
    rows: Iterable<ChatListRowFfi>,
    activeAccountIdHex: String?,
): AccountUnreadValue =
    AccountUnreadValue(
        unreadCount = accountUnreadCount(rows, activeAccountIdHex, emptyMap()),
        freshness = AccountUnreadFreshness.CONFIRMED,
        hasManualUnread = accountHasManualUnread(rows, activeAccountIdHex, emptyMap()),
    )
