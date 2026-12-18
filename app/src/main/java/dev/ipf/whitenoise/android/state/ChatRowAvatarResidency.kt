package dev.ipf.whitenoise.android.state

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.AvatarLoadRecovery
import dev.ipf.whitenoise.android.core.ChatRowAvatarPixels
import dev.ipf.whitenoise.android.core.rowSizedAvatar
import dev.ipf.whitenoise.android.media.DisplayAvatarKey
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

// Rows held ahead of the scroll direction for each row held behind it.
private const val AHEAD_PER_BEHIND = 2

// Room left for rows the viewport shows while the window moves.
private const val RESIDENT_ROW_MARGIN = 8

// Rows past the viewport, in residency order and counting rows without a picture, that may decode MDK's bytes. Each
// new group picture starts its own sandboxed decoder, so farther rows take only pixels already in memory or on disk.
private const val DECODE_ROWS_BEYOND_VIEWPORT = 12

/** The rows in display order and the viewport over them, as the residency worker sees it. */
internal data class ChatRowAvatarWindow<T>(
    val rows: List<T>,
    val first: Int,
    val last: Int,
    val forward: Boolean,
)

/**
 * Keeps row-sized pictures for the rows of [windows] in memory, nearest to the viewport first, so a row has its
 * picture on the first frame it is visible however fast the list moves. A picture comes from the shared decode cache,
 * then this account's display copy on disk, then, for rows near the viewport, MDK's stored bytes, whose decode also
 * writes the display copy for the next start. Stops once [owns] reports that the account, runtime or cache lifetime
 * it started for has ended.
 */
internal suspend fun WhiteNoiseAppState.keepChatRowAvatarsResident(
    accountRef: String,
    edgePx: Int,
    windows: StateFlow<ChatRowAvatarWindow<ChatListItem>?>,
    owns: () -> Boolean,
) = keepRowAvatarsResident(windows, edgePx, owns, { it.residentAvatarKey(accountRef) }) { window, index, key, start ->
    val item = window.rows[index]
    val pixels = cachedRowPixels(key, edgePx) ?: storedRowPixels(item, accountRef, edgePx, start.mayDecode, owns)
    // Worker reads and decodes touch the shared cache too; keep the rows visible now ahead of farther rows there.
    val latest = windows.value ?: window
    for (visible in latest.first..latest.last) {
        latest.rows
            .getOrNull(visible)
            ?.residentAvatarKey(accountRef)
            ?.let(AvatarImageLoader::cachedImage)
    }
    when {
        pixels == null -> if (start.mayDecode) RowFill.MISSING else RowFill.DEFERRED
        owns() &&
            ChatRowAvatarPixels.put(
                key,
                ChatRowAvatarPixels.Entry(pixels.image, edgePx, pixels.animated),
                start.epoch,
                pixels.rowCopy,
            ) ->
            RowFill.FILLED
        else -> RowFill.MISSING
    }
}

/** What a fill found: pixels, nothing, or nothing in memory or on disk while its decode waits for the viewport. */
internal enum class RowFill { FILLED, MISSING, DEFERRED }

/**
 * The residency loop. It keeps up to [CHAT_ROW_PARALLEL_FILLS] fills running, each for the nearest row still missing
 * in the latest window, so a moving viewport reorders the remaining work but never cancels a fill in progress. It
 * re-plans whenever a fill finishes, the window moves or avatar loading recovers. A row whose fill found nothing is
 * skipped until the rows change or avatar loading recovers; one left waiting for its decode is retried once it nears
 * the viewport. The loop parks once every candidate is held, and stops
 * starting fills once [owns] is false.
 */
internal suspend fun <T> keepRowAvatarsResident(
    windows: StateFlow<ChatRowAvatarWindow<T>?>,
    edgePx: Int,
    owns: () -> Boolean,
    keyOf: (T) -> String?,
    fill: suspend (window: ChatRowAvatarWindow<T>, index: Int, key: String, start: FillStart) -> RowFill,
) = coroutineScope {
    val plan = ResidencyPlan(keyOf, edgePx)
    val done = Channel<FillResult>(Channel.UNLIMITED)
    val changed = Channel<Unit>(Channel.CONFLATED)
    val watcher = launch { merge(windows, AvatarLoadRecovery.revision).collect { changed.send(Unit) } }
    while (owns()) {
        windows.value?.let { window ->
            plan.update(window, AvatarLoadRecovery.revision.value)
            plan.startFills { index, key, started ->
                launch { done.send(started.finished(fill(window, index, key, started))) }
            }
        }
        select {
            done.onReceive(plan::record)
            changed.onReceive {}
        }
    }
    watcher.cancel()
}

/** Fills the residency loop runs at once, so reads and decodes for different rows overlap. */
internal const val CHAT_ROW_PARALLEL_FILLS = 3

/**
 * What a fill started under: its row, the tier's clear epoch, the plan's rows and recovery generation, and whether
 * the row was near enough to the viewport to decode.
 */
internal class FillStart(
    val key: String,
    val epoch: Long,
    val generation: Int,
    val mayDecode: Boolean,
) {
    fun finished(outcome: RowFill) = FillResult(this, outcome)
}

internal class FillResult(
    val start: FillStart,
    val outcome: RowFill,
)

/** The loop's view of which rows to fill next. Only the loop coroutine touches it. */
private class ResidencyPlan<T>(
    private val keyOf: (T) -> String?,
    private val edgePx: Int,
) {
    private val failed = HashSet<String>()
    private val deferred = HashSet<String>()
    private val inFlight = HashSet<String>()
    private var generation = 0
    private var failedRevision = AvatarLoadRecovery.revision.value
    private var keyed: List<T>? = null
    private var keys = emptyArray<String?>()
    private var ordered: ChatRowAvatarWindow<T>? = null
    private var candidates = emptyList<Int>()
    private var decodable = emptySet<Int>()

    fun update(
        window: ChatRowAvatarWindow<T>,
        revision: Long,
    ) {
        if (window.rows !== keyed || revision != failedRevision) {
            keys = window.rows.map(keyOf).toTypedArray()
            keyed = window.rows
            ordered = null
            failed.clear()
            deferred.clear()
            failedRevision = revision
            generation++
        }
        if (ordered !== window) {
            val order = residencyOrder(window.first, window.last, window.rows.size, window.forward)
            candidates = residentCandidates(order, keys, edgePx)
            // Distance counts every row, so one picture far down a sparse list does not decode on open.
            decodable = order.take(window.last - window.first + 1 + DECODE_ROWS_BEYOND_VIEWPORT).toHashSet()
            // Refresh recency farthest first, so the tier evicts rows outside this window before rows inside it.
            ChatRowAvatarPixels.touch(candidates.asReversed().mapNotNull { keys[it] })
            ordered = window
        }
    }

    /**
     * Starts the nearest candidates that are not held, failed, waiting for the viewport or already being filled, while
     * slots are free. Only rows within [DECODE_ROWS_BEYOND_VIEWPORT] rows of the viewport may decode.
     */
    fun startFills(launchFill: (index: Int, key: String, started: FillStart) -> Unit) {
        for (index in candidates) {
            if (inFlight.size >= CHAT_ROW_PARALLEL_FILLS) return
            val key = checkNotNull(keys[index])
            val mayDecode = index in decodable
            val waiting = key in failed || key in inFlight || (!mayDecode && key in deferred)
            if (!waiting && !ChatRowAvatarPixels.contains(key, edgePx)) {
                inFlight += key
                launchFill(index, key, FillStart(key, ChatRowAvatarPixels.epoch(), generation, mayDecode))
            }
        }
    }

    /**
     * A row is skipped as failed only when its fill found nothing under the current rows, recovery revision and
     * clear epoch; a failure that started before a recovery, a rows change or a clear is retried. A row left waiting
     * for its decode is retried once it is among the rows that may decode; once filled, it is no longer waiting, so if
     * the tier later evicts it, a far fill reads the display copy its decode wrote.
     */
    fun record(result: FillResult) {
        val start = result.start
        inFlight -= start.key
        if (start.generation != generation || start.epoch != ChatRowAvatarPixels.epoch()) return
        when (result.outcome) {
            RowFill.MISSING -> failed += start.key
            RowFill.DEFERRED -> deferred += start.key
            RowFill.FILLED -> deferred -= start.key
        }
    }
}

private fun ChatListItem.residentAvatarKey(accountRef: String): String? {
    val asset = selectedAvatarAsset?.takeIf(AvatarAssetFfi::isRenderable)
    return asset?.cacheKey(accountRef)
}

/** Rows with a drawable stored picture, nearest to the viewport first, limited to what the tier holds. */
private fun residentCandidates(
    order: List<Int>,
    keys: Array<String?>,
    edgePx: Int,
): List<Int> {
    val limit = (ChatRowAvatarPixels.capacity(edgePx) - RESIDENT_ROW_MARGIN).coerceAtLeast(1)
    val seen = HashSet<String>()
    return order
        .asSequence()
        .filter { index -> keys[index]?.let(seen::add) == true }
        .take(limit)
        .toList()
}

/** Visible rows, then rows outward from the viewport, [AHEAD_PER_BEHIND] in the scroll direction per row behind. */
internal fun residencyOrder(
    first: Int,
    last: Int,
    rowCount: Int,
    forward: Boolean,
): List<Int> {
    if (rowCount <= 0) return emptyList()
    val start = first.coerceIn(0, rowCount - 1)
    val end = last.coerceIn(start, rowCount - 1)
    val order = ArrayList<Int>(rowCount)
    for (index in start..end) order.add(index)
    val ahead = if (forward) (end + 1 until rowCount).iterator() else (start - 1 downTo 0).iterator()
    val behind = if (forward) (start - 1 downTo 0).iterator() else (end + 1 until rowCount).iterator()
    while (ahead.hasNext() || behind.hasNext()) {
        repeat(AHEAD_PER_BEHIND) { if (ahead.hasNext()) order.add(ahead.next()) }
        if (behind.hasNext()) order.add(behind.next())
    }
    return order
}

/** Pixels ready to publish; [rowCopy] is false when [image] is a full decode already no larger than a row. */
private class RowPixels(
    val image: ImageBitmap,
    val rowCopy: Boolean,
    val animated: Boolean?,
)

private suspend fun cachedRowPixels(
    key: String,
    edgePx: Int,
): RowPixels? =
    AvatarImageLoader.cachedImage(key)?.let { cached ->
        val animated = AvatarImageLoader.cachedAnimationClassification(key)
        val sized = withContext(Dispatchers.Default) { rowSizedAvatar(cached, edgePx) }
        RowPixels(sized, rowCopy = sized !== cached, animated = animated)
    }

/** This account's display copy on disk, else, if [mayDecode], MDK's stored bytes, whose decode writes that copy. */
private suspend fun WhiteNoiseAppState.storedRowPixels(
    item: ChatListItem,
    accountRef: String,
    edgePx: Int,
    mayDecode: Boolean,
    owns: () -> Boolean,
): RowPixels? {
    val asset = item.selectedAvatarAsset ?: return null
    val displayKey = item.displayAvatarKey(accountRef, asset)
    val restored = displayKey?.let { readDisplayRowPixels(it, accountRef, edgePx) }
    val decoded =
        if (restored == null && mayDecode && owns()) {
            durableAvatar(
                asset,
                accountRef,
                acquireMissing = false,
                domain = chatListAvatarDomain(item, accountRef),
                abandonable = true,
                displayKey = displayKey,
                checkDisplayCache = false,
            )
        } else {
            null
        }
    return restored
        ?: decoded?.let {
            val animated = asset.cacheKey(accountRef)?.let(AvatarImageLoader::cachedAnimationClassification)
            val sized = withContext(Dispatchers.Default) { rowSizedAvatar(it, edgePx) }
            RowPixels(sized, rowCopy = sized !== it, animated = animated)
        }
}

private suspend fun WhiteNoiseAppState.readDisplayRowPixels(
    displayKey: DisplayAvatarKey,
    accountRef: String,
    edgePx: Int,
): RowPixels? {
    val generation = displayAvatars.generation(accountRef)
    return withContext(Dispatchers.IO) {
        runCatchingCancellable {
            displayAvatars.read(displayKey, generation)?.let { pixels ->
                val sized = rowSizedAvatar(pixels.bitmap, edgePx)
                val display = DisplayBitmaps.toHardwareForDisplay(sized)
                if (sized !== pixels.bitmap) pixels.bitmap.recycle()
                RowPixels(display.asImageBitmap(), rowCopy = true, animated = pixels.animated)
            }
        }.getOrNull()
    }
}
