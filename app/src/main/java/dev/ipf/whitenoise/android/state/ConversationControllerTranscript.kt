package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.core.ConversationTranscriptExport
import dev.ipf.whitenoise.android.core.ConversationTranscriptTimelineReader
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.media.captureSharedPlaintextWrite
import dev.ipf.whitenoise.android.media.legacySharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import dev.ipf.whitenoise.android.media.withSharedPlaintextWrite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant

/** Shares arm expiry after reading the timeline, under the same lock as the first plaintext write. */
internal suspend fun ConversationController.exportConversationTranscriptFile(
    cacheDir: File,
    beforeWrite: suspend () -> Unit = {},
): File? {
    val account = conversationAccountRef?.takeIf { ownsRetainedForegroundPresentation } ?: return null
    // One timestamp for the whole export so the JSON `exported_at` and the
    // file name stamp match instead of drifting across two now() reads.
    val exportedAt = Instant.now()
    val writePermit = captureSharedPlaintextWrite(account)
    return runCatchingCancellable {
        val messages =
            withContext(Dispatchers.Default) {
                ConversationTranscriptExport.fetchAllMessages(
                    timelineReader =
                        object : ConversationTranscriptTimelineReader {
                            override suspend fun timelineMessages(
                                accountRef: String,
                                query: TimelineMessageQueryFfi,
                            ): TimelinePageFfi =
                                appState.marmotIo(MarmotTraceSection.TIMELINE_READ) {
                                    timelineMessages(accountRef, query)
                                }
                        },
                    accountRef = account,
                    groupIdHex = group.groupIdHex,
                )
            }
        val data =
            withContext(Dispatchers.Default) {
                val document = ConversationTranscriptExport.makeDocument(group, messages, exportedAt)
                ConversationTranscriptExport.encodeJson(document)
            }
        withSharedPlaintextWrite(writePermit) {
            beforeWrite()
            ConversationTranscriptExport.writeTemporaryFile(
                cacheDir = cacheDir,
                prefixes =
                    ConversationTranscriptExport.FilePrefixes(
                        current = sharedPlaintextPrefix(appState.appContext, account),
                        preview = legacySharedPlaintextPrefix(account),
                    ),
                data = data,
                groupIdHex = group.groupIdHex,
                exportedAt = exportedAt,
            )
        }
    }.onFailure {
        appState.presentFailure(R.string.toast_couldnt_export_transcript, "CONVERSATION_TRANSCRIPT_EXPORT", it)
    }.getOrNull()
}

/** The counterparty of a direct chat, including one with a custom group title. */
internal val ConversationController.dmPeerAccount: String?
    get() =
        resolvedDirectPeerAccount(
            directChat = isDm,
            pendingInvite = group.pendingConfirmation,
            members = members,
            activeAccountIdHex = boundAccountIdHex,
            fallbackPeerAccount = avatarAccount,
        )

/** Prefer the live DM roster; an unnamed accepted invite can use its avatar peer until the roster arrives. */
internal fun resolvedDirectPeerAccount(
    directChat: Boolean,
    pendingInvite: Boolean,
    members: List<AppGroupMemberRecordFfi>,
    activeAccountIdHex: String?,
    fallbackPeerAccount: String?,
): String? =
    if (directChat && !pendingInvite) {
        conversationIdentityProjection(members, activeAccountIdHex, fallbackPeerAccount).otherMemberAccount
    } else {
        null
    }

/** Captures one Android player owner only while its originating conversation can still accept actions. */
internal fun ConversationController.voicePlaybackSource(
    appState: WhiteNoiseAppState,
    messageId: String,
    titleCopy: GroupTitleCopy,
    focusMessage: Boolean = true,
): VoicePlaybackSource? {
    val account = boundAccountRef
    if (account == null ||
        appState.activeAccountRef != account ||
        !acceptsConversationActionOwner(account, group.groupIdHex)
    ) {
        return null
    }
    return VoicePlaybackSource(account, group.groupIdHex, messageId, title(titleCopy), focusMessage)
}

/**
 * Rows the app keeps beyond MDK's bounded window.
 *
 * MDK retains at most 200 rows and trims the far end as its window slides, so before this the app
 * dropped whatever the window dropped: three older pages evicted the newest rows, a jump back to
 * them needed a whole-list swap, and a new arrival while reading rebuilt the transcript. The app
 * now keeps every row it has shown as long as the window stays contiguous with them, up to
 * [MAX_RETAINED_TIMELINE_ROWS], evicts from whichever end is farthest from the rows the latest
 * window covers, and drops only the rows a window proves gone (see [departedRetainedIds]).
 */
internal const val MAX_RETAINED_TIMELINE_ROWS = 600

/**
 * Where a replaced window's ordinals start. An extended window aligns its rows to the ordinal of a
 * row both hold, which for an older page means counting down from it; starting a replacement this
 * high keeps that subtraction inside the unsigned range for any conversation a reader can page.
 */
internal const val AUTHORITATIVE_ORDER_BASE: ULong = 4_294_967_296uL // 2^32

/** Copies the mutable record, bridge and ordinal indexes before suspending on the preparation dispatcher. */
internal fun ConversationController.currentWindowApplySnapshot(): WindowApplySnapshot =
    currentWindowApplySnapshot(
        heldRecords = timelineRecords.values,
        pendingProjectionIds = pendingProjectionsAwaitingBridge.keys,
        heldOrder = authoritativeTimelineOrderByMessageId,
    )

/**
 * Installs the prepared ordinals: a replacement starts from nothing, an extension merges the page's
 * aligned ordinals over the ones retained rows already carry.
 */
internal fun ConversationController.installAuthoritativeOrder(prepared: PreparedWindowApply) {
    if (prepared.mode == WindowApplyMode.REPLACE) authoritativeTimelineOrderByMessageId.clear()
    authoritativeTimelineOrderByMessageId.putAll(prepared.authoritativeOrder)
}

/**
 * Keeps the retained timeline under [MAX_RETAINED_TIMELINE_ROWS] by dropping the rows farthest from
 * the window just applied, oldest-end and newest-end alike, so what the reader is looking at and
 * what MDK is following both survive. Rows without an ordinal, pending-bridge rows and optimistic
 * rows are never candidates.
 */
internal fun ConversationController.pruneRetainedTimelineRows(prepared: PreparedWindowApply) {
    val excess = timelineRecords.size - MAX_RETAINED_TIMELINE_ROWS
    if (excess <= 0 || prepared.authoritativeOrder.isEmpty()) return
    val windowLow = prepared.authoritativeOrder.values.min()
    val windowHigh = prepared.authoritativeOrder.values.max()
    val protected = prepared.authoritativeOrder.keys + pendingProjectionsAwaitingBridge.keys
    timelineRecords.keys
        .asSequence()
        .filter { it !in protected }
        .mapNotNull { id ->
            authoritativeTimelineOrderByMessageId[id]?.let { id to distanceOutside(it, windowLow, windowHigh) }
        }.filter { (_, distance) -> distance > 0uL }
        .sortedByDescending { (_, distance) -> distance }
        .take(excess)
        .forEach { (id, _) -> removeProjectedRecord(id) }
}

/**
 * Held rows an extending page proves gone: any held row beyond an edge the page marks final, since
 * MDK's window is contiguous and nothing can lie past a final edge. Rows beyond an edge with more
 * history behind it were merely slid past and stay retained, as does a row the exact send bridge
 * still owns ([pendingProjectionIds]), whatever the page says. A held row ordered inside the span of
 * [pageOrder] that the page no longer carries would also be gone, but a removal inside the span
 * moves the rows after it, so `windowOrderShift` already turns such a page into a replacement; the
 * interior branch here only guarantees an EXTEND never keeps a row inside its span that the page lacks.
 */
internal fun departedRetainedIds(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
    pageOrder: Map<String, ULong>,
    pendingProjectionIds: Set<String> = emptySet(),
): Set<String> {
    if (pageOrder.isEmpty()) return emptySet()
    val low = pageOrder.values.min()
    val high = pageOrder.values.max()
    val pageIds = page.messages.mapTo(HashSet(page.messages.size)) { it.messageIdHex }
    return heldOrder
        .filter { (id, ordinal) ->
            id !in pageIds &&
                id !in pendingProjectionIds &&
                when {
                    ordinal < low -> !page.hasMoreBefore
                    ordinal > high -> !page.hasMoreAfter
                    else -> true
                }
        }.keys
}

/** How far [order] lies outside the closed range, zero when inside it. */
private fun distanceOutside(
    order: ULong,
    low: ULong,
    high: ULong,
): ULong =
    when {
        order < low -> low - order
        order > high -> order - high
        else -> 0uL
    }
