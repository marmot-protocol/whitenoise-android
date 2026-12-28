package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal data class SharedLinkStatus(
    val loading: Boolean,
    val retry: (() -> Unit)?,
    val onOpen: (() -> Unit)? = null,
)

internal data class SharedHistoryLink(
    val entry: MediaInventory.UrlEntry,
    val expiresAt: ULong?,
)

/** How far back a search for links goes. */
internal enum class SharedLinkReach {
    NewestPage,
    FirstMatch,
    FullHistory,
    ;

    /** Whether a search that has read a page, and [found] a link or not, goes on to the page before it. */
    fun readsOn(found: Boolean): Boolean = this == FullHistory || (this == FirstMatch && !found)
}

/**
 * Details looks for links only on the newest page, unless the chat has no attachments to offer Shared: a chat without
 * links would otherwise have all of its messages read on every visit. An open Shared page looks for the first link, and
 * opening Links keeps the full history for the rest of that visit. An answer is reused until a message changes, and
 * one without links is checked against the newest page.
 * [attachments] is null until they were looked up, and a lookup that failed shows no attachment.
 */
@Composable
internal fun rememberSharedMediaTiles(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    openCategory: SharedContentCategory?,
    attachments: SharedAttachments?,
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
            var openedLinks by remember(openCategory != null) { mutableStateOf(false) }
            val offersAttachments = attachments == null || (attachments.known && attachments.categories.isNotEmpty())
            // The tiles are empty while they are built again, so the last answer stays until they are ready.
            var attachmentsLoaded by remember { mutableStateOf(true) }
            if (!loaded.isLoading) attachmentsLoaded = loaded.hasAttachments
            val noAttachments = !offersAttachments && !attachmentsLoaded
            val reach =
                when {
                    openedLinks -> SharedLinkReach.FullHistory
                    openCategory != null || noAttachments -> SharedLinkReach.FirstMatch
                    else -> SharedLinkReach.NewestPage
                }
            val (links, status) = rememberSharedLinks(controller, appState, account, group, reach)
            links to status.copy(onOpen = { openedLinks = true })
        }
    return loaded.copy(urls = rows.urls, urlSections = rows.sections, linkStatus = status)
}

/** A scan holds only its link rows and derives their month sections off the composition thread. */
@Suppress("CyclomaticComplexMethod")
@Composable
private fun rememberSharedLinks(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    reach: SharedLinkReach,
): Pair<SharedLinkRows, SharedLinkStatus> {
    val generation = appState.runtimeGeneration
    val hiddenKey = remember(account, group) { MessageHidePreferences.preferenceKey(account, group) }
    val observedHidden = hiddenKey?.let { appState.hiddenMessageIdsByAccountGroup[it]?.value }
    val suppressed = controller.deletedMessageIds + controller.pendingTimelineRemovedMessageIds
    val owner = remember(observedHidden, suppressed, appState.runtimeMirrors.blocks.users) { Any() }
    val readOwner = remember(owner, reach) { Any() }
    val invalidations = remember(owner) { MutableStateFlow(SharedLinkInvalidation()) }
    val invalidation by invalidations.collectAsState()
    // Keep observing across Details and Shared so presenting probe rows does not leave an observation gap.
    val observing = remember(owner) { AtomicBoolean() }
    val wakeups = rememberSharedLinkWakeups(owner, appState, account, group, invalidations, observing)
    var history by rememberSharedLinkHistory(owner)
    var pendingInitialRead by remember(readOwner) { mutableStateOf(invalidations.value.needsRead(reach, history)) }
    var failed by remember(readOwner) { mutableStateOf(false) }

    fun stillOwnsRead(): Boolean =
        appState.runtimeGeneration == generation &&
            appState.activeAccountRef == account &&
            controller.acceptsConversationActionOwner(account, group)
    LaunchedEffect(readOwner) {
        // The observer starts the first read. The reader of the previous reach may have been cancelled with a wakeup
        // that it had received but not started on, so whatever still needs a read is asked for again.
        if (observing.get() && invalidations.value.asksAgain(reach, history)) wakeups.trySend(Unit)
        for (ignored in wakeups) {
            if (failed) pendingInitialRead = true
            failed = false
            val before = invalidations.value
            val wanted = before.reachToRead(reach, history)
            val firstRows: ((SharedLinkRows) -> Boolean)? =
                if (reach == SharedLinkReach.FullHistory && !before.all && !history.hasVisibleLinks(before.ids)) {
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
                    val rows = readChatLinkHistory(appState, account, group, suppressed, wanted, firstRows)
                    before.joined(rows, history, wanted)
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
            if (reach != SharedLinkReach.FullHistory) wakeups.trySend(Unit)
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
    /** Times the event stream was opened again. A change can be missed in between, so rows stay only until a read. */
    val gaps: Int = 0,
) {
    /** Whether a search of a new [reach] has to read, or [rows] already answer it and no change affects them. */
    fun needsRead(
        reach: SharedLinkReach,
        rows: SharedLinkRows,
    ): Boolean = reach == SharedLinkReach.FullHistory || all || gaps > 0 || ids.isNotEmpty() || !rows.canAnswer(reach)

    /**
     * Whether a reader that starts has to read. An answer without links is checked again, because the event stream can
     * skip a new link.
     */
    fun asksAgain(
        reach: SharedLinkReach,
        rows: SharedLinkRows,
    ): Boolean = needsRead(reach, rows) || rows.urls.isEmpty()

    /** The search to run now. [rows] that already answer [reach] are only checked against the newest page. */
    fun reachToRead(
        reach: SharedLinkReach,
        rows: SharedLinkRows,
    ): SharedLinkReach = if (needsRead(reach, rows)) reach else SharedLinkReach.NewestPage

    /** The rows just [read], followed by the [older] ones when the search left them out and they can still be right. */
    suspend fun joined(
        read: SharedLinkRows,
        older: SharedLinkRows,
        wanted: SharedLinkReach,
    ): SharedLinkRows {
        val keepsOlder = wanted == SharedLinkReach.NewestPage && !all && gaps == 0
        return if (keepsOlder) read.followedBy(older, changed = ids) else read
    }

    /** An event with unknown affected rows withdraws the whole projection until the next complete read. */
    fun withChanged(changed: Set<String>) =
        copy(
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

/** Probes after subscribing, which sets [observing], and refreshes on changes that can replace link rows. */
@Composable
private fun rememberSharedLinkWakeups(
    owner: Any,
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    invalidations: MutableStateFlow<SharedLinkInvalidation>,
    observing: AtomicBoolean,
): Channel<Unit> {
    val wakeups = remember(owner) { Channel<Unit>(Channel.CONFLATED) }
    val runtimeKey = appState.marmotOrNull()?.let(::SameInstanceKey)
    LaunchedEffect(wakeups, runtimeKey) {
        val runtime = runtimeKey?.value
        val opened = {
            if (observing.getAndSet(true)) invalidations.update { it.copy(gaps = it.gaps + 1) }
            true
        }
        if (runtime == null) {
            opened()
            wakeups.send(Unit)
        } else {
            val touched: (MarmotEventFfi) -> Boolean = { event ->
                val changed = invalidatedSharedLinkMessages(event, account, group)
                if (changed != null) invalidations.update { it.withChanged(changed) }
                changed != null
            }
            while (observeLibraryChanges(runtime, account, wakeups, touched, opened)) {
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
    val reach: SharedLinkReach? = null,
) {
    /** Whether a search of [wanted] would find nothing new: a link is there, or a search as wide found none. */
    fun canAnswer(wanted: SharedLinkReach): Boolean {
        val foundNone = urls.isEmpty() && reach != null && reach >= wanted
        return foundNone || hasVisibleLinks(emptySet())
    }

    /**
     * These rows of the newest page and then the rows of [earlier], which can be older. A row that expired or whose
     * message is among the [changed] ones is left out. Without a change, the older history stays searched.
     */
    suspend fun followedBy(
        earlier: SharedLinkRows,
        changed: Set<String>,
    ): SharedLinkRows =
        withContext(Dispatchers.Default) {
            val now = (System.currentTimeMillis() / MILLIS_PER_SECOND).toULong()
            val expired = earlier.expiries.filterValues { it <= now }.keys
            val replaced = urls.mapTo(hashSetOf()) { it.messageIdHex } + changed + expired
            val older = earlier.urls.filterNot { it.messageIdHex in replaced }
            val searched = if (changed.isEmpty()) listOfNotNull(reach, earlier.reach).maxOrNull() else reach
            copy(urls = urls + older, expiries = earlier.expiries + expiries, reach = searched)
                .groupedIn(ZoneId.systemDefault())
        }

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
 */
private suspend fun readChatLinkHistory(
    appState: WhiteNoiseAppState,
    account: String,
    group: String,
    suppressed: Set<String>,
    reach: SharedLinkReach,
    firstRows: ((SharedLinkRows) -> Boolean)?,
): SharedLinkRows =
    withContext(Dispatchers.Default) {
        val hidden = withContext(Dispatchers.IO) { appState.requireHiddenMessageIdsInGroup(account, group) }
        val links =
            readSharedLinkHistory(
                group,
                hidden + suppressed,
                reach = reach,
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
                appState.marmotIo { messageSearchNativeGate.read { timelineMessages(account, query) } }
            }
        links.toSharedLinkRows().copy(reach = reach)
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
    reach: SharedLinkReach = SharedLinkReach.FullHistory,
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
    } while (page.hasMoreBefore && reach.readsOn(found = links.isNotEmpty()))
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
