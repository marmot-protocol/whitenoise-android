package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.SHARED_ATTACHMENT_CATEGORIES
import dev.ipf.whitenoise.android.state.SharedAttachmentCategoryProbe
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Starts fresh native reads after resume, keeping only the loaded extent for this chat and account. */
@Composable
internal fun rememberGroupAttachmentPager(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): GroupAttachmentPager? {
    val owner = LocalLifecycleOwner.current
    val lifecycleState by owner.lifecycle.currentStateAsState()
    val account = attachmentLibraryAccount(controller.boundAccountRef, appState.activeAccountRef) ?: return null
    val group = controller.group.groupIdHex
    val generation = appState.runtimeGeneration
    var extent by remember(controller, account, group, generation) { mutableStateOf(GroupAttachmentExtent()) }
    var sessionGeneration by remember(owner) { mutableIntStateOf(0) }
    if (!lifecycleState.isAtLeast(Lifecycle.State.STARTED)) return null
    val runtime = remember(generation) { appState.marmot() }

    @Suppress("MissingUseCall") // The pager spans composition and is closed on stop and disposal below.
    val pager =
        remember(controller, account, group, generation, owner, sessionGeneration) {
            GroupAttachmentPager(
                reader =
                    object : GroupAttachmentReader {
                        /** Native async discovery is already off the host thread. */
                        override suspend fun page(cursor: AttachmentHistoryCursor?): AttachmentPageReadFfi =
                            runtime.attachmentHistoryPage(account, group, GROUP_ATTACHMENT_PAGE_SIZE.toUInt(), cursor)

                        /** The retained runtime and account are identical to the page owner. */
                        override suspend fun version() = runtime.attachmentHistoryVersion(account, group)
                    },
                resume = extent,
                isCurrent = {
                    appState.runtimeGeneration == generation &&
                        appState.activeAccountRef == account &&
                        controller.acceptsConversationActionOwner(account, group)
                },
            )
        }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP, owner) {
        pager.close()
        sessionGeneration++
    }
    DisposableEffect(pager) { onDispose { pager.close() } }
    val state = pager.state
    SideEffect {
        val settled = !state.resuming && !state.loading && !state.failed
        if (state.initialized && settled) {
            extent = GroupAttachmentExtent(state.entries.size, state.entries.lastOrNull()?.slotKey())
        }
    }
    val wakeups = attachmentWakeups(pager, controller, appState, runtime, account, group)
    LaunchedEffect(pager) {
        for (ignored in wakeups) pager.refresh()
    }
    return pager
}

/** Pairs drawn tiles with the pager snapshot they represent. */
internal data class GroupAttachmentProjection(
    val tiles: SharedMediaTiles,
    private val sourceEntries: List<AttachmentEntryFfi>? = null,
) {
    /** Waits until the pager and tile projection both cover the current range. */
    fun isRangeLoading(state: GroupAttachmentState): Boolean =
        tiles.isLoading ||
            state.loading ||
            (state.initialized && sourceEntries != state.entries)
}

/**
 * Keeps the existing projection during append and drops it when the pager invalidates its rows. A new time zone groups
 * the same entries again: the earlier months stay until the new ones are ready, and a slower earlier grouping is
 * cancelled.
 */
@Composable
internal fun rememberGroupAttachmentTiles(
    state: GroupAttachmentState,
    accountId: String?,
    project: suspend (List<AttachmentEntryFfi>, String?, ZoneId) -> SharedMediaTiles = { entries, id, zone ->
        withContext(Dispatchers.Default) { attachmentLibraryTiles(entries, id, zone) }
    },
): State<GroupAttachmentProjection> {
    if (!state.initialized && state.failed) {
        return rememberUpdatedState(GroupAttachmentProjection(emptySharedMediaTiles()))
    }
    val entries = state.entries.takeIf { state.initialized && !state.resuming }
    val zone = rememberSharedMediaZone()
    return key(state.projectionGeneration, state.initialized, accountId) {
        produceState(GroupAttachmentProjection(emptySharedMediaTiles().copy(isLoading = true)), entries, zone) {
            if (entries != null) value = GroupAttachmentProjection(project(entries, accountId, zone), entries)
        }
    }
}

/**
 * One conflated wakeup stream per [owner]: local visibility inputs (the loaded chat window, deletions, blocks) and
 * native attachment projection events, which also cover history outside the loaded window. Conflation lets a busy chat
 * queue one more read instead of cancelling the one in flight.
 */
@Composable
@Suppress("LongParameterList") // The owner and the five inputs that scope one chat's wakeups.
private fun attachmentWakeups(
    owner: Any,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    runtime: MarmotInterface?,
    account: String,
    group: String,
): Channel<Unit> {
    val wakeups = remember(owner) { Channel<Unit>(Channel.CONFLATED) }
    // Block/retention/local visibility updates also need a probe even when the loaded chat window is unchanged.
    LaunchedEffect(owner, controller.timeline, controller.deletedMessageIds, appState.runtimeMirrors.blocks.users) {
        wakeups.send(Unit)
    }
    if (runtime != null) {
        LaunchedEffect(owner) {
            while (true) {
                observeAttachmentChanges(runtime, account, group, wakeups)
                delay(ATTACHMENT_OBSERVER_RETRY_MS)
            }
        }
    }
    return wakeups
}

/** The attachment [categories] to offer. They are not [known] after a failed read, and may then be out of date. */
internal data class SharedAttachments(
    val categories: Set<AttachmentCategoryFfi>,
    val known: Boolean = true,
)

/**
 * Which shared attachment categories MDK's local index holds for this chat, so Details lists only destinations with
 * content. Null until the first read lands; callers then use the loaded window alone. A read that fails before any
 * answer reports every category, so attachments older than the loaded window stay reachable, and a later failure
 * keeps the last answer. Checks the native version on the attachment pager's wakeups.
 */
@Composable
internal fun rememberSharedAttachmentCategories(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): SharedAttachments? {
    val account = attachmentLibraryAccount(controller.boundAccountRef, appState.activeAccountRef) ?: return null
    val group = controller.group.groupIdHex
    val generation = appState.runtimeGeneration
    // A new owner starts from null, so another chat's or account's categories never show here.
    return key(account, group, generation) {
        var categories by remember { mutableStateOf<SharedAttachments?>(null) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val lifecycleState by lifecycle.currentStateAsState()
        // Like the pager, scan only while the screen is started; returning rescans and keeps the last answer meanwhile.
        if (lifecycleState.isAtLeast(Lifecycle.State.STARTED)) {
            val owner = remember { Any() }
            val runtime = remember { runCatching { appState.marmot() }.getOrNull() }
            val wakeups = attachmentWakeups(owner, controller, appState, runtime, account, group)
            LaunchedEffect(owner, lifecycle) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    SharedAttachmentCategoryProbe(appState, account, group).use { probe ->
                        // Resume can happen before Compose sees a stopped frame.
                        wakeups.trySend(Unit)
                        for (ignored in wakeups) {
                            val read = runCatchingCancellable { probe.refresh() }.getOrNull()
                            if (appState.runtimeGeneration == generation && appState.activeAccountRef == account) {
                                categories = mergeSharedCategories(read, categories)
                            }
                        }
                    }
                }
            }
        }
        categories
    }
}

/**
 * The categories to show after a read: a successful [read] wins, a failed one keeps [previous], and a failure before
 * any answer offers every category so attachments outside the loaded window stay reachable.
 */
internal fun mergeSharedCategories(
    read: Set<AttachmentCategoryFfi>?,
    previous: SharedAttachments?,
): SharedAttachments {
    if (read != null) return SharedAttachments(read)
    return SharedAttachments(previous?.categories ?: SHARED_ATTACHMENT_CATEGORIES, known = false)
}

/** A still-mounted controller must never read its former account after the active account switches. */
internal fun attachmentLibraryAccount(
    bound: String?,
    active: String?,
): String? = bound?.takeIf { it == active }

/** Keeps acquisition and destruction on the same dispatcher so cancellation cannot drop an owned handle. */
private suspend fun observeAttachmentChanges(
    runtime: MarmotInterface,
    account: String,
    group: String,
    wakeups: Channel<Unit>,
) = withContext(Dispatchers.IO) {
    val subscription = runCatchingCancellable { runtime.subscribeEvents() }.getOrNull()
    try {
        // Subscribe before probing so a mutation during initial discovery cannot be lost.
        wakeups.send(Unit)
        if (subscription != null) {
            runCatchingCancellable {
                while (true) {
                    val event = subscription.next() ?: break
                    if (attachmentProjectionTouched(event, account, group)) wakeups.send(Unit)
                }
            }
        }
    } finally {
        subscription?.let { withContext(NonCancellable) { runCatching { it.destroy() } } }
    }
}

private const val ATTACHMENT_OBSERVER_RETRY_MS = 5_000L

/** Projection wakeups are matched outside the bounded chat window, including old-row invalidations. */
internal fun attachmentProjectionTouched(
    event: MarmotEventFfi,
    account: String,
    group: String,
): Boolean {
    val update = (event as? MarmotEventFfi.ProjectionUpdated)?.update ?: return false
    return update.accountLabel == account && update.update.groupIdHex == group
}

/**
 * Displays native shared slots, retaining MDK order, authored indexes and source time. Inline emoji
 * artwork stays in the pager's collection so filtering never changes native continuation or refresh.
 * The month sections follow [zone].
 */
internal fun attachmentLibraryTiles(
    entries: List<AttachmentEntryFfi>,
    accountId: String?,
    zone: ZoneId = ZoneId.systemDefault(),
): SharedMediaTiles {
    val visuals = mutableListOf<SharedMediaTile>()
    val voice = mutableListOf<SharedMediaRow>()
    val files = mutableListOf<SharedMediaRow>()
    entries.forEach { entry ->
        if (entry.role != AttachmentRoleFfi.SHARED) return@forEach
        val attachment = entry.attachment as? MediaAttachmentOutcomeFfi.Accepted ?: return@forEach
        val index = attachment.attachmentIndex.toInt()
        val mine = entry.sender.equals(accountId, ignoreCase = true)
        when (entry.category) {
            AttachmentCategoryFfi.IMAGE, AttachmentCategoryFfi.VIDEO ->
                visuals +=
                    SharedMediaTile(
                        entry.messageIdHex,
                        index,
                        attachment.reference,
                        mine,
                        entry.timelineAt,
                        entry.sender,
                        isVideo = entry.category == AttachmentCategoryFfi.VIDEO,
                    )
            AttachmentCategoryFfi.AUDIO -> voice += entry.libraryRow(attachment, mine)
            AttachmentCategoryFfi.FILE -> files += entry.libraryRow(attachment, mine)
            AttachmentCategoryFfi.REJECTED -> Unit
        }
    }
    val images = visuals.filterNot { it.isVideo }
    val videos = visuals.filter { it.isVideo }
    return SharedMediaTiles(
        visuals,
        images,
        videos,
        voice,
        files,
        emptyList(),
        canonicalMediaSections(images, zone) { it.recordedAt },
        canonicalMediaSections(videos, zone) { it.recordedAt },
        canonicalMediaSections(voice, zone) { it.recordedAt },
        canonicalMediaSections(files, zone) { it.recordedAt },
        emptyList(),
        voice.isNotEmpty() || files.isNotEmpty(),
        visualSections = canonicalMediaSections(visuals, zone) { it.recordedAt },
    )
}

/** Audio and document rows retain the same authored source slot as visual tiles. */
private fun AttachmentEntryFfi.libraryRow(
    attachment: MediaAttachmentOutcomeFfi.Accepted,
    mine: Boolean,
) = SharedMediaRow(messageIdHex, attachment.attachmentIndex.toInt(), attachment.reference, mine, timelineAt, sender)

/** Consecutive month runs in [zone] preserve native order even when canonical order and display time disagree. */
private fun <T> canonicalMediaSections(
    items: List<T>,
    zone: ZoneId,
    timestamp: (T) -> ULong,
): List<MediaMonthSection<T>> {
    val sections = mutableListOf<MediaMonthSection<T>>()
    var start = 0
    while (start < items.size) {
        val month = monthKeyForMedia(timestamp(items[start]), zone)
        var end = start + 1
        while (end < items.size && monthKeyForMedia(timestamp(items[end]), zone) == month) end++
        sections += MediaMonthSection(month, items.subList(start, end), zone, "$month-$start")
        start = end
    }
    return sections
}
