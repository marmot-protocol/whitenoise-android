package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.agent.isAgentOwnThreadMessage
import dev.ipf.whitenoise.android.core.discoverableWebLinkTargets
import dev.ipf.whitenoise.android.core.discoverableWebLinks
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.HiddenMessageStoreUnavailableException
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.messageSearchNativeGate
import dev.ipf.whitenoise.android.state.requireHiddenMessageIdsInGroup
import dev.ipf.whitenoise.android.state.retentionDeadlineForSearch
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.searchPage
import dev.ipf.whitenoise.android.ui.SameInstanceKey
import dev.ipf.whitenoise.android.ui.chats.observeLibraryChanges
import dev.ipf.whitenoise.android.ui.conversation.rememberForwardEligibilityNowSeconds
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.Locale

internal data class SharedLinkStatus(
    val loading: Boolean,
    val retry: (() -> Unit)?,
    val onOpen: (() -> Unit)? = null,
)

internal data class SharedHistoryLink(
    val entry: MediaInventory.UrlEntry,
    val expiresAt: ULong?,
)

/**
 * Use the presence probe until Links opens, then keep its full history for the rest of that Shared visit.
 *
 * A chat without links makes the probe read all of its messages, so Details starts it only while no attachment offers
 * Shared: [attachments] is empty, or still unknown with nothing in the loaded messages. Reading [attachments] can take
 * many pages of custom emoji, and a recent link must not wait for that, so the newest page is read meanwhile. Older
 * pages wait for an empty answer. Otherwise links are read only while Shared is open ([openCategory]).
 */
@Composable
internal fun rememberSharedMediaTiles(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    openCategory: SharedContentCategory?,
    attachments: Set<AttachmentCategoryFfi>?,
): SharedMediaTiles {
    val loaded by rememberSharedMediaTilesState(controller, appState)
    val account = attachmentLibraryAccount(controller.boundAccountRef, appState.activeAccountRef)
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (account == null || !lifecycle.isAtLeast(Lifecycle.State.STARTED)) {
        return loaded
    }
    val group = controller.group.groupIdHex
    val (rows, status) =
        key(controller, account, group, appState.runtimeGeneration) {
            // Only the first build of the loaded messages holds the search back; later ones must not restart it.
            var loadedOnce by remember { mutableStateOf(false) }
            if (!loaded.isLoading) loadedOnce = true
            val attachmentsOfferShared =
                if (attachments == null) !loadedOnce || loaded.hasAttachments else attachments.isNotEmpty()
            val needsLinks = openCategory != null || !attachmentsOfferShared
            val olderPages = rememberUpdatedState(openCategory != null || attachments?.isEmpty() == true)
            if (needsLinks) {
                var openedLinks by remember(openCategory != null) { mutableStateOf(false) }
                val (links, status) =
                    rememberSharedLinks(controller, appState, account, group, openedLinks) {
                        snapshotFlow { olderPages.value }.first { it }
                    }
                links to status.copy(onOpen = { openedLinks = true })
            } else {
                SharedLinkRows() to null
            }
        }
    return loaded.copy(urls = rows.urls, urlSections = rows.sections, linkStatus = status)
}

/**
 * A scan holds only its link rows and derives their month sections off the composition thread. It reads the newest page
 * at once and each older one after [awaitOlderPages], which must stay valid across recompositions.
 */
@Suppress("CyclomaticComplexMethod", "LongParameterList")
@Composable
private fun rememberSharedLinks(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    fullHistory: Boolean,
    awaitOlderPages: suspend () -> Unit,
): Pair<SharedLinkRows, SharedLinkStatus> {
    val generation = appState.runtimeGeneration
    val hiddenKey = remember(account, group) { MessageHidePreferences.preferenceKey(account, group) }
    val observedHidden = hiddenKey?.let { appState.hiddenMessageIdsByAccountGroup[it]?.value }
    val suppressed = controller.deletedMessageIds + controller.pendingTimelineRemovedMessageIds
    val owner = remember(observedHidden, suppressed, appState.runtimeMirrors.blocks.users) { Any() }
    val readOwner = remember(owner, fullHistory) { Any() }
    val invalidations = remember(owner) { MutableStateFlow(SharedLinkInvalidation()) }
    val invalidation by invalidations.collectAsState()
    // Keep observing across Details and Shared so presenting probe rows does not leave an observation gap.
    val wakeups = rememberSharedLinkWakeups(owner, appState, account, group, invalidations)
    var history by rememberSharedLinkHistory(owner)
    var startedReading by remember(owner) { mutableStateOf(false) }
    var pendingInitialRead by remember(readOwner) { mutableStateOf(true) }
    var failed by remember(readOwner) { mutableStateOf(false) }

    fun stillOwnsRead(): Boolean =
        appState.runtimeGeneration == generation &&
            appState.activeAccountRef == account &&
            controller.acceptsConversationActionOwner(account, group)
    LaunchedEffect(readOwner) {
        // The observer starts the first read. A mode change requests a new read on the same subscription.
        if (startedReading) wakeups.trySend(Unit)
        for (ignored in wakeups) {
            startedReading = true
            if (failed) pendingInitialRead = true
            failed = false
            val before = invalidations.value
            val firstRows: ((SharedLinkRows) -> Boolean)? =
                if (fullHistory && !before.all && !history.hasVisibleLinks(before.ids)) {
                    { rows ->
                        when {
                            invalidations.value != before || !stillOwnsRead() -> true
                            !rows.hasVisibleLinks(before.ids) -> false
                            else -> {
                                pendingInitialRead = true
                                history = rows
                                true
                            }
                        }
                    }
                } else {
                    null
                }
            val read =
                runCatchingCancellable {
                    readChatLinkHistory(appState, account, group, suppressed, fullHistory, firstRows, awaitOlderPages)
                }
            if (!stillOwnsRead()) break
            if (invalidations.compareAndSet(before, SharedLinkInvalidation())) {
                history = read.getOrDefault(SharedLinkRows())
                failed = read.isFailure
                pendingInitialRead = false
            }
        }
    }
    val rows =
        rememberUnexpiredSharedLinkRows(history, readOwner) {
            // The presence probe needs a new page if its last visible link expires while Details is open.
            if (!fullHistory) wakeups.trySend(Unit)
        }
    val retry: (() -> Unit)? = if (failed) ({ wakeups.trySend(Unit) }) else null
    val visible = remember(rows, invalidation) { invalidation.visibleRows(rows) }
    return (visible ?: SharedLinkRows()) to SharedLinkStatus(invalidation.isLoading(visible, pendingInitialRead), retry)
}

/**
 * The link rows read for [owner]. A new time zone groups them again from memory: the earlier months stay until the new
 * ones are ready, and a grouping for an earlier zone or for rows that a read has replaced is dropped.
 */
@Composable
private fun rememberSharedLinkHistory(owner: Any): MutableState<SharedLinkRows> {
    val history = remember(owner) { mutableStateOf(SharedLinkRows()) }
    val zone = rememberSharedMediaZone()
    val rows = history.value
    LaunchedEffect(SameInstanceKey(rows), zone) {
        if (rows.isGroupedIn(zone)) return@LaunchedEffect
        val regrouped = withContext(Dispatchers.Default) { rows.groupedIn(zone) }
        if (history.value === rows) history.value = regrouped
    }
    return history
}

private data class SharedLinkInvalidation(
    val revision: Long = 0,
    val ids: Set<String> = emptySet(),
    val all: Boolean = false,
) {
    /** An event with unknown affected rows withdraws the whole projection until the next complete read. */
    fun withChanged(changed: Set<String>) =
        SharedLinkInvalidation(
            revision = revision + 1,
            ids = ids + changed,
            all = all || changed.isEmpty(),
        )

    /** Keep unaffected rows visible until the replacement scan completes. */
    fun visibleRows(rows: SharedLinkRows): SharedLinkRows? = if (all) null else rows.excluding(ids)

    /** A temporarily empty projection is still loading until the read settles. */
    fun isLoading(
        rows: SharedLinkRows?,
        pendingInitialRead: Boolean,
    ): Boolean {
        val awaitingRows = revision > 0 && rows?.urls?.isEmpty() == true
        return pendingInitialRead || rows == null || awaitingRows
    }
}

/** Probes after subscribing and refreshes on changes that can replace link rows. */
@Composable
private fun rememberSharedLinkWakeups(
    owner: Any,
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    invalidations: MutableStateFlow<SharedLinkInvalidation>,
): Channel<Unit> {
    val wakeups = remember(owner) { Channel<Unit>(Channel.CONFLATED) }
    val runtimeKey = appState.marmotOrNull()?.let(::SameInstanceKey)
    LaunchedEffect(wakeups, runtimeKey) {
        val runtime = runtimeKey?.value
        if (runtime == null) {
            wakeups.send(Unit)
        } else {
            val touched: (MarmotEventFfi) -> Boolean = { event ->
                val changed = invalidatedSharedLinkMessages(event, account, group)
                if (changed != null) invalidations.update { it.withChanged(changed) }
                changed != null
            }
            while (observeLibraryChanges(runtime, account, wakeups, touched = touched)) {
                delay(LINK_OBSERVER_RETRY_MILLIS)
            }
        }
    }
    return wakeups
}

private const val LINK_OBSERVER_RETRY_MILLIS = 5_000L

/** Affected message IDs, an empty set for an unscoped update, or null for an unrelated update. */
internal fun invalidatedSharedLinkMessages(
    event: MarmotEventFfi,
    account: String,
    group: String,
): Set<String>? {
    val changes =
        (event as? MarmotEventFfi.ProjectionUpdated)
            ?.update
            ?.takeIf { it.accountLabel == account && it.update.groupIdHex == group }
            ?.update
            ?.changes ?: return null
    return if (changes.isEmpty()) {
        emptySet()
    } else {
        changes.mapNotNull { it.changedLinkMessage() }.toSet().takeIf { it.isNotEmpty() }
    }
}

/** Receipts and other updates that leave a link's body alone need no history scan. */
private fun TimelineMessageChangeFfi.changedLinkMessage(): String? =
    when (this) {
        is TimelineMessageChangeFfi.Remove -> messageIdHex
        is TimelineMessageChangeFfi.Upsert ->
            when (trigger) {
                TimelineUpdateTriggerFfi.NEW_MESSAGE, TimelineUpdateTriggerFfi.AGENT_ITEM ->
                    message.messageIdHex.takeIf { discoverableWebLinks(message.contentTokens).isNotEmpty() }
                TimelineUpdateTriggerFfi.REACTION_ADDED, TimelineUpdateTriggerFfi.REACTION_REMOVED,
                TimelineUpdateTriggerFfi.RECEIPT_CHANGED, TimelineUpdateTriggerFfi.REPLY_PREVIEW_CHANGED,
                -> null
                else -> message.messageIdHex
            }
    }

private data class SharedLinkRows(
    val urls: List<MediaInventory.UrlEntry> = emptyList(),
    val sections: List<MediaMonthSection<IndexedValue<MediaInventory.UrlEntry>>> = emptyList(),
    val expiries: Map<String, ULong> = emptyMap(),
) {
    /** A removed or expired row cannot hold up an eligible replacement page. */
    fun hasVisibleLinks(invalidatedIds: Set<String>): Boolean {
        val now = (System.currentTimeMillis() / MILLIS_PER_SECOND).toULong()
        return urls.any { entry ->
            entry.messageIdHex !in invalidatedIds && (expiries[entry.messageIdHex]?.let { it > now } != false)
        }
    }

    /** Whether every row is already under its month in [zone]. */
    fun isGroupedIn(zone: ZoneId): Boolean = sections.all { it.zone == zone }

    /** The same rows under their months in [zone]. */
    fun groupedIn(zone: ZoneId): SharedLinkRows {
        val months = groupIntoMonthSections(urls.withIndex().toList(), zone) { it.value.recordedAt }
        return copy(sections = months)
    }

    /** Withdraw rows by message ID while retaining the other rows in their existing sections. */
    fun excluding(ids: Set<String>): SharedLinkRows =
        if (ids.isEmpty()) {
            this
        } else {
            SharedLinkRows(
                urls = urls.filterNot { it.messageIdHex in ids },
                sections =
                    sections.mapNotNull { section ->
                        val items = section.items.filterNot { it.value.messageIdHex in ids }
                        section.copy(items = items).takeIf { items.isNotEmpty() }
                    },
            )
        }
}

/** Remove expired rows without clearing unrelated links during a refresh. */
@Composable
private fun rememberUnexpiredSharedLinkRows(
    rows: SharedLinkRows,
    readOwner: Any,
    onAllExpired: () -> Unit,
): SharedLinkRows {
    val instance = SameInstanceKey(rows)
    val expiries = remember(instance) { rows.expiries.values.toList() }
    val now = rememberForwardEligibilityNowSeconds(expiries)
    val unexpired = remember(instance, now) { rows.excluding(rows.expiries.filterValues { it <= now }.keys) }
    // Compare rows from this composition. A read can publish new ones before the effect starts.
    val allExpired = rows.urls.isNotEmpty() && unexpired.urls.isEmpty()
    LaunchedEffect(readOwner, allExpired) { if (allExpired) onAllExpired() }
    return unexpired
}

private const val LINK_HISTORY_PAGE_SIZE = 200u
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Resolve the chat's local hides, then read one bounded native page at a time. An unreadable hide list fails the
 * read with [HiddenMessageStoreUnavailableException], so no link from a message hidden with "Delete for me" shows.
 * [beforeOlderPage] runs before every page but the newest and can hold the read back.
 */
@Suppress("LongParameterList")
private suspend fun readChatLinkHistory(
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    suppressed: Set<String>,
    fullHistory: Boolean,
    firstRows: ((SharedLinkRows) -> Boolean)?,
    beforeOlderPage: suspend () -> Unit,
): SharedLinkRows =
    withContext(Dispatchers.Default) {
        val hidden = withContext(Dispatchers.IO) { appState.requireHiddenMessageIdsInGroup(account, group) }
        val links =
            readSharedLinkHistory(
                group,
                hidden + suppressed,
                stopAfterFirstMatch = !fullHistory,
                readCanonicalHides = { canonical ->
                    withContext(Dispatchers.IO) { appState.requireHiddenMessageIdsInGroup(account, canonical) }
                },
                onFirstLinks =
                    if (firstRows == null) {
                        null
                    } else {
                        { links ->
                            val rows = links.toSharedLinkRows()
                            withContext(Dispatchers.Main.immediate) { firstRows(rows) }
                        }
                    },
            ) { query ->
                if (query.before != null) beforeOlderPage()
                appState.marmotIo { messageSearchNativeGate.read { timelineMessages(account, query) } }
            }
        links.toSharedLinkRows()
    }

/** Keeps the sections and retention deadlines identical for early rows and the completed read. */
private fun List<SharedHistoryLink>.toSharedLinkRows(): SharedLinkRows {
    val urls = map(SharedHistoryLink::entry)
    val expiries =
        buildMap {
            for (link in this@toSharedLinkRows) link.expiresAt?.let { put(link.entry.messageIdHex, it) }
        }
    return SharedLinkRows(urls, expiries = expiries).groupedIn(ZoneId.systemDefault())
}

/**
 * Walks authoritative local pages in wall-clock order. A false result from [onFirstLinks] asks for
 * another offer when a later page adds links.
 */
@Suppress("LongParameterList")
internal suspend fun readSharedLinkHistory(
    group: String,
    hiddenIds: Set<String>,
    nowSeconds: () -> ULong = { (System.currentTimeMillis() / MILLIS_PER_SECOND).toULong() },
    stopAfterFirstMatch: Boolean = false,
    readCanonicalHides: suspend (String) -> Set<String> = { emptySet() },
    onFirstLinks: (suspend (List<SharedHistoryLink>) -> Boolean)? = null,
    readPage: suspend (TimelineMessageQueryFfi) -> TimelinePageFfi,
): List<SharedHistoryLink> {
    val requestedHides = hiddenIds.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) }
    val hides = mutableMapOf<String, Set<String>>(group to requestedHides)
    val links = mutableListOf<SharedHistoryLink>()
    var cursor: Triple<ULong, String, String>? = null
    var offerFirstLinks = onFirstLinks != null
    do {
        currentCoroutineContext().ensureActive()
        val query =
            TimelineMessageQueryFfi.searchPage(
                groupIdHex = group,
                search = null,
                sender = null,
                since = null,
                until = null,
                attachmentType = 0u,
                cursor = cursor,
                limit = LINK_HISTORY_PAGE_SIZE,
            )
        val page = readPage(query)
        val next = page.messages.firstOrNull()?.let { Triple(it.timelineAt, it.messageIdHex, it.groupIdHex) }
        check(!page.hasMoreBefore || next != null) { "Shared link history has no continuation cursor" }
        check(
            next == null ||
                cursor == null ||
                next.first < cursor.first ||
                (next.first == cursor.first && next.second < cursor.second),
        ) { "Shared link history cursor did not advance" }
        val now = nowSeconds()
        val previousLinkCount = links.size
        // MDK may return the same chat under its authenticated successor ID.
        for (record in page.messages.asReversed()) {
            val hidden =
                hides.getOrPut(record.groupIdHex) {
                    requestedHides + readCanonicalHides(record.groupIdHex).map { it.lowercase(Locale.ROOT) }
                }
            links += record.sharedLinks(hidden, now)
        }
        if (offerFirstLinks && page.hasMoreBefore && links.size > previousLinkCount) {
            offerFirstLinks = onFirstLinks?.invoke(links.toList()) == false
        }
        cursor = next
    } while (page.hasMoreBefore && (!stopAfterFirstMatch || links.isEmpty()))
    return links
}

/** Project the visible web destinations of a retained message. */
private fun TimelineMessageRecordFfi.sharedLinks(
    hidden: Set<String>,
    now: ULong,
): List<SharedHistoryLink> {
    val expiry = retentionDeadlineForSearch(this)
    val expired = expiry?.let { it <= now } == true
    val invalid = deleted || invalidationStatus != null || expired
    val visible = messageIdHex.lowercase(Locale.ROOT) !in hidden
    val searchable = ChatListMessageSearch.isSearchableKind(kind, thread != null)
    if (invalid || !visible || !searchable) return emptyList()
    val hasTranscriptDestination = !isAgentOwnThreadMessage()
    return discoverableWebLinkTargets(contentTokens)
        .groupBy { it.url }
        .mapNotNull { (url, links) ->
            if (parsedOpenableMarkdownLink(url) == null) return@mapNotNull null
            val verdict = links.firstNotNullOfOrNull { it.verdict }
            val reasons = links.flatMap { it.verdict?.confirmationReasons.orEmpty() }.distinct()
            val entry =
                MediaInventory.UrlEntry(
                    messageIdHex,
                    sender,
                    timelineAt,
                    url,
                    verdict?.copy(confirmationReasons = reasons),
                    hasTranscriptDestination,
                )
            SharedHistoryLink(entry, expiry)
        }
}
