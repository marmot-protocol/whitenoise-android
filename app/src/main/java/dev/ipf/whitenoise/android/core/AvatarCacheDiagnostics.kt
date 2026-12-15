package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicLongArray

/** Counts avatar presentation work during an explicit debug benchmark window, without keys or pixels. */
internal object AvatarCacheDiagnostics {
    private const val METRIC_COUNT = 6
    private val profile = AtomicLongArray(METRIC_COUNT)
    private val group = AtomicLongArray(METRIC_COUNT)

    @Volatile
    private var collecting = false

    /** Starts a bounded measurement; release builds never enable collection. */
    fun start() {
        if (!BuildConfig.DEBUG) return
        collecting = false
        for (index in 0 until METRIC_COUNT) {
            profile.set(index, 0)
            group.set(index, 0)
        }
        collecting = true
    }

    /** Stops collection before taking a stable, identifier-free snapshot. */
    fun stop(): AvatarCacheSnapshot {
        collecting = false
        return snapshot()
    }

    /** Reads counters between scroll passes without resetting the active measurement. */
    fun snapshot(): AvatarCacheSnapshot = AvatarCacheSnapshot(profile.snapshot(), group.snapshot())

    /** Records a lookup, whether it came from first-frame peeking or an explicit load. */
    fun lookup(
        kind: AvatarCacheKind,
        hit: Boolean,
    ) = count(kind, if (hit) AvatarCacheMetric.HIT else AvatarCacheMetric.MISS)

    /** Records one actual Android-to-MDK fetch-adapter invocation. It does not imply HTTP. */
    fun fetch(kind: AvatarCacheKind) = count(kind, AvatarCacheMetric.FETCH)

    /** Records one bitmap decode attempt. */
    fun decode(kind: AvatarCacheKind) = count(kind, AvatarCacheMetric.DECODE)

    /** Records one in-flight request joined by another caller. */
    fun deduplicated(kind: AvatarCacheKind) = count(kind, AvatarCacheMetric.DEDUPLICATED)

    /** Counts joined URL or stored-avatar work without treating banner requests as avatars. */
    fun deduplicatedProfile(variant: ProfileImageVariant) {
        if (variant == ProfileImageVariant.AVATAR) deduplicated(AvatarCacheKind.PROFILE)
    }

    /** Records capacity/trim eviction, excluding replacement, clear, and account teardown. */
    fun evicted(kind: AvatarCacheKind) = count(kind, AvatarCacheMetric.EVICTED)

    /** Adds one counter only while an explicit debug measurement is active. */
    private fun count(
        kind: AvatarCacheKind,
        metric: AvatarCacheMetric,
    ) {
        if (!collecting || !BuildConfig.DEBUG) return
        (if (kind == AvatarCacheKind.PROFILE) profile else group).incrementAndGet(metric.ordinal)
    }

    /** Copies atomic values into an immutable per-cache result. */
    private fun AtomicLongArray.snapshot() =
        AvatarCacheCounts(
            hits = get(AvatarCacheMetric.HIT.ordinal),
            misses = get(AvatarCacheMetric.MISS.ordinal),
            evictions = get(AvatarCacheMetric.EVICTED.ordinal),
            fetchCalls = get(AvatarCacheMetric.FETCH.ordinal),
            decodeCalls = get(AvatarCacheMetric.DECODE.ordinal),
            deduplicated = get(AvatarCacheMetric.DEDUPLICATED.ordinal),
        )
}

/** The two independent 16 MiB chat-list avatar caches. */
internal enum class AvatarCacheKind { PROFILE, GROUP }

private enum class AvatarCacheMetric { HIT, MISS, EVICTED, FETCH, DECODE, DEDUPLICATED }

/** One cache's counters; values never include a URL, account, group, or image. */
internal data class AvatarCacheCounts(
    val hits: Long,
    val misses: Long,
    val evictions: Long,
    val fetchCalls: Long,
    val decodeCalls: Long,
    val deduplicated: Long,
)

/** A bounded measurement of the two independent decoded-bitmap caches. */
internal data class AvatarCacheSnapshot(
    val profile: AvatarCacheCounts,
    val group: AvatarCacheCounts,
)

/** Opaque decoded-pixel publication signal, with no image bytes or protocol identity retained. */
internal object AvatarCacheChanges {
    private val changes = MutableStateFlow(Any())
    val revision = changes.asStateFlow()

    /** Presentation consumers can revisit cached pixels; this signal never schedules acquisition. */
    fun published() {
        changes.value = Any()
    }
}

internal fun localeInvariantFold(value: String): String = value.lowercase(Locale.ROOT)

/**
 * Deliberately narrower than `ChatListItem.removedFromGroup`, which answers
 * "is the row inert" for badge suppression. Only the engine's authoritative
 * `selfMembership` counts here, so a voluntary exit, an in-flight leave, a
 * disband, or a roster that hasn't loaded self yet never reads as an eviction —
 * an eviction is the one membership change the user gets no other signal for.
 */
internal fun chatListItemEvicted(item: ChatListItem): Boolean =
    item.group.selfMembership == SelfMembershipFfi.REMOVED ||
        item.projection?.selfMembership == SelfMembershipFfi.REMOVED

// At least as long as the truncated id prefix shown in group details, so a
// copied prefix matches while short hex-looking words ("cafe") stay plain text.
internal const val GROUP_ID_SEARCH_MIN_LENGTH = 8

internal fun looksLikeGroupIdNeedle(ciNeedle: String): Boolean =
    ciNeedle.length >= GROUP_ID_SEARCH_MIN_LENGTH && ciNeedle.all { it in '0'..'9' || it in 'a'..'f' }

internal fun canonicalChatListGroupId(groupIdHex: String): String = localeInvariantFold(groupIdHex.trim())

internal data class ChatListSearchCandidate<T>(
    val value: T,
    val groupIdHex: String,
    val nostrGroupIdHex: String,
    val displayTitle: String,
    val previewText: String,
    val description: String,
)

/**
 * The chat rows a search shows: identifier, title and metadata matches in that order. Matching messages are not
 * chat rows; they are paged separately as message results (#1944).
 */
internal data class ChatListSearchSections<T>(
    val groups: List<T>,
) {
    /** The rows in display order. */
    fun orderedItems(): List<T> = groups
}

private enum class ChatListSynchronousSearchMatch {
    IDENTIFIER,
    TITLE,
    METADATA,
    NONE,
}

private val ChatListSynchronousSearchMatch.priority: Int
    get() =
        when (this) {
            ChatListSynchronousSearchMatch.IDENTIFIER -> 4
            ChatListSynchronousSearchMatch.TITLE -> 3
            ChatListSynchronousSearchMatch.METADATA -> 2
            ChatListSynchronousSearchMatch.NONE -> 0
        }

@Suppress("ReturnCount") // Ordered guard clauses avoid computing lower-priority matches after a hit.
private fun <T> ChatListSearchCandidate<T>.synchronousMatch(ciNeedle: String): ChatListSynchronousSearchMatch {
    if (
        looksLikeGroupIdNeedle(ciNeedle) &&
        (
            canonicalChatListGroupId(groupIdHex).contains(ciNeedle) ||
                canonicalChatListGroupId(nostrGroupIdHex).contains(ciNeedle)
        )
    ) {
        return ChatListSynchronousSearchMatch.IDENTIFIER
    }
    if (localeInvariantFold(displayTitle).contains(ciNeedle)) return ChatListSynchronousSearchMatch.TITLE
    if (localeInvariantFold(previewText).contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
    if (localeInvariantFold(description).contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
    return ChatListSynchronousSearchMatch.NONE
}

/**
 * Classifies candidates by identifier, title or metadata match, the strongest winning per canonical id. With
 * [messageOnly] — a sender, date or content filter, which only messages can satisfy — only a copied group
 * identifier still lists its chat.
 */
internal fun <T> projectChatListSearchCandidates(
    candidates: List<ChatListSearchCandidate<T>>,
    rawQuery: String,
    folderChatIds: Set<String>? = null,
    messageOnly: Boolean = false,
): ChatListSearchSections<T> {
    val ciNeedle = localeInvariantFold(rawQuery.trim())
    val canonicalFolderIds = folderChatIds?.mapTo(mutableSetOf(), ::canonicalChatListGroupId)
    val classifiedById = linkedMapOf<String, Pair<T, ChatListSynchronousSearchMatch>>()

    candidates.forEach { candidate ->
        val canonicalId = canonicalChatListGroupId(candidate.groupIdHex)
        if (canonicalFolderIds != null && canonicalId !in canonicalFolderIds) return@forEach
        val synchronousMatch =
            if (ciNeedle.isEmpty()) ChatListSynchronousSearchMatch.METADATA else candidate.synchronousMatch(ciNeedle)
        val match =
            when {
                synchronousMatch == ChatListSynchronousSearchMatch.IDENTIFIER -> synchronousMatch
                messageOnly -> ChatListSynchronousSearchMatch.NONE
                else -> synchronousMatch
            }
        val previous = classifiedById[canonicalId]
        if (previous == null || match.priority > previous.second.priority) {
            classifiedById[canonicalId] = candidate.value to match
        }
    }
    return ChatListSearchSections(
        groups =
            classifiedById.values
                .filter { it.second == ChatListSynchronousSearchMatch.IDENTIFIER }
                .map(Pair<T, ChatListSynchronousSearchMatch>::first) +
                classifiedById.values
                    .filter { it.second == ChatListSynchronousSearchMatch.TITLE }
                    .map(Pair<T, ChatListSynchronousSearchMatch>::first) +
                classifiedById.values
                    .filter { it.second == ChatListSynchronousSearchMatch.METADATA }
                    .map(Pair<T, ChatListSynchronousSearchMatch>::first),
    )
}

/** Projects the chat list into the search sections, applying the folder scope and the message-only rule. */
internal fun projectChatListSearchSections(
    source: List<ChatListItem>,
    rawQuery: String,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
    folderChatIds: Set<String>? = null,
    // The prototype hides plain chat rows while a sender / date / content
    // filter is active: the matching messages are listed as message results.
    messageOnly: Boolean = false,
): ChatListSearchSections<ChatListItem> {
    if (rawQuery.trim().isEmpty() && !messageOnly) {
        val canonicalFolderIds = folderChatIds?.mapTo(mutableSetOf(), ::canonicalChatListGroupId)
        val folderItems =
            if (canonicalFolderIds == null) {
                source
            } else {
                source.filter { canonicalChatListGroupId(it.group.groupIdHex) in canonicalFolderIds }
            }
        return ChatListSearchSections(groups = folderItems)
    }

    return projectChatListSearchCandidates(
        candidates =
            source.map { item ->
                ChatListSearchCandidate(
                    value = item,
                    groupIdHex = item.group.groupIdHex,
                    nostrGroupIdHex = item.group.nostrGroupIdHex,
                    displayTitle = chatListItemDisplayTitle(item, appState, titleCopy),
                    previewText = item.projectedPreviewText(),
                    description = item.group.description,
                )
            },
        rawQuery = rawQuery,
        folderChatIds = folderChatIds,
        messageOnly = messageOnly,
    )
}

/** The chat rows a search and folder scope leave visible, in display order. */
internal fun applyChatListSearchAndFilter(
    source: List<ChatListItem>,
    rawQuery: String,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
    // Non-null when a folder chip is selected: the effective chat ids
    // (lowercased, manual plus rule matches) that folder contains. Every
    // folder — seeded defaults included — filters through this one path.
    folderChatIds: Set<String>? = null,
): List<ChatListItem> =
    projectChatListSearchSections(
        source = source,
        rawQuery = rawQuery,
        appState = appState,
        titleCopy = titleCopy,
        folderChatIds = folderChatIds,
    ).orderedItems()
