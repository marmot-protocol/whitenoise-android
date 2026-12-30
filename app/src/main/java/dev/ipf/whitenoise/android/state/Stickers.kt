package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Sonar sticker packs (kind 30031) are public Nostr events. A sticker message is
// a kind-9 whose `sticker` tag names the pack, the shortcode and the image's
// SHA-256. MDK authorizes, downloads and verifies every image; its bytes come
// from a public URL the pack's author chose, so loading one discloses this
// device's IP address to that server.

/** One sticker's immutable identity: pack, shortcode and image hash. */
data class StickerKey(
    val packCoordinate: String,
    val shortcode: String,
    val plaintextSha256: String,
) {
    /** The MDK reference for this sticker. */
    val ref: StickerRefFfi get() = StickerRefFfi(packCoordinate, shortcode, plaintextSha256)

    companion object {
        /** The key of a received sticker reference. */
        fun from(ref: StickerRefFfi) = StickerKey(ref.packCoordinate, ref.shortcode, ref.plaintextSha256)

        /** The key of a sticker from a pack. */
        fun from(sticker: StickerFfi) = StickerKey(sticker.packCoordinate, sticker.shortcode, sticker.plaintextSha256)
    }
}

/** A decoded sticker image with the sticker record MDK verified it against. */
data class LoadedSticker<I>(
    val image: I,
    val sticker: StickerFfi,
)

/** The sticker packs one account is adding or removing now, at most one change per pack. Main-confined. */
class StickerPackChanges {
    /** The coordinates of the packs being added or removed. */
    private var changing: Set<String> by mutableStateOf(emptySet())

    /** Whether the pack at [coordinate] is being added or removed. */
    fun isChanging(coordinate: String): Boolean = coordinate in changing

    /** Runs [change], an add or remove of the pack at [coordinate], unless one is already under way for that pack. */
    suspend fun changeOnce(
        coordinate: String,
        change: suspend () -> Unit,
    ) {
        if (isChanging(coordinate)) return
        changing += coordinate
        try {
            change()
        } finally {
            changing -= coordinate
        }
    }
}

/** The most packs one native sticker pack read returns. */
internal const val STICKER_PACK_LIST_LIMIT = 100u

/**
 * One account's sticker packs as the picker and timeline need them, shared by all
 * of its conversations. Main-confined; MDK owns the packs, this only holds the last
 * installed list it returned.
 */
class StickerLibrary(
    private val packs: suspend (installedOnly: Boolean, search: String?) -> List<StickerPackFfi>,
    private val syncPacks: suspend () -> Unit,
    private val fetchPack: suspend (input: String) -> StickerPackFfi,
    private val installPack: suspend (input: String) -> StickerPackFfi,
    private val uninstallPack: suspend (input: String) -> Unit,
    /** MDK's share link for a coordinate, naming the relays the pack was found on; null when none is available. */
    private val packShareLink: suspend (coordinate: String) -> String? = { null },
) {
    /** The link or address each pack was last opened from, so installing it asks the same relay hints. */
    private val openedFrom = HashMap<String, String>()

    /** The installed packs from the last successful read. */
    var installed: List<StickerPackFfi> by mutableStateOf(emptyList())
        private set

    /** Whether [installed] holds a successful read. */
    var hasLoadedInstalled: Boolean by mutableStateOf(false)
        private set

    /** Whether the first read has finished, successfully or not, so [installed] can decide a received sticker. */
    var hasTriedInstalled: Boolean by mutableStateOf(false)
        private set

    /** Whether the latest installed read failed and settled; a successful read clears it. */
    var installedReadFailed: Boolean by mutableStateOf(false)
        private set

    /** The adds and removes under way, kept here so a pack page opened meanwhile shows them. */
    val changes = StickerPackChanges()

    private val loadMutex = Mutex()
    private val syncMutex = Mutex()
    private var synced = false

    /**
     * Numbers installed reads as they start; [appliedInstalledRead] is the newest outcome applied. An install or
     * uninstall takes a number too, so a read that started before it can't overwrite its effect.
     */
    private var installedReadSequence = 0L
    private var appliedInstalledRead = 0L

    /** Whether the pack at [coordinate] was in the last installed list. */
    fun isInstalled(coordinate: String): Boolean = installed.any { it.coordinate == coordinate }

    /** Reads the installed packs once; concurrent callers share the first read. */
    suspend fun loadInstalledIfNeeded() {
        if (hasLoadedInstalled) return
        loadMutex.withLock { if (!hasLoadedInstalled) reloadInstalled() }
    }

    /**
     * A failed read keeps the last list and settles as [installedReadFailed]; the next caller tries again. A read,
     * or a read failure, that overlapped an install or uninstall is dropped, because it may predate that change. Reads
     * can also finish out of order, so one that started before an already applied read is dropped too.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun reloadInstalled() {
        val sequence = ++installedReadSequence

        /** Whether this read is still the newest outcome to apply; claims the slot when it is. */
        fun claim(): Boolean = (sequence > appliedInstalledRead).also { if (it) appliedInstalledRead = sequence }
        try {
            val read = packs(true, null)
            if (claim()) {
                installed = read
                hasLoadedInstalled = true
                installedReadFailed = false
            }
        } catch (throwable: Throwable) {
            rethrowIfCancellation(throwable)
            if (claim()) installedReadFailed = true
        }
        hasTriedInstalled = true
    }

    /** Fetches pack events from relays once per account unless [force]d; throws when relays fail. */
    suspend fun sync(force: Boolean = false) {
        if (synced && !force) return
        syncMutex.withLock {
            if (synced && !force) return
            syncPacks()
            synced = true
        }
        reloadInstalled()
    }

    /**
     * Cached packs the person hasn't installed, optionally filtered by [search]. [onCapped] hears whether the native
     * read reached [STICKER_PACK_LIST_LIMIT], judged before any pack is filtered out here.
     */
    suspend fun discover(
        search: String,
        onCapped: (Boolean) -> Unit = {},
    ): List<StickerPackFfi> {
        val query = search.trim().ifEmpty { null }
        val installedCoordinates = installed.mapTo(HashSet()) { it.coordinate }
        val read = packs(false, query)
        onCapped(read.size >= STICKER_PACK_LIST_LIMIT.toInt())
        return read.filter { pack ->
            !pack.installed && pack.coordinate !in installedCoordinates && pack.stickers.isNotEmpty()
        }
    }

    /** The pack an naddr or share link names, fetched from the account's relays plus the input's relay hints. */
    suspend fun lookUp(input: String): StickerPackFfi = fetchPack(input).also { openedFrom[it.coordinate] = input }

    /**
     * Installs [pack] through the link it was opened from, so a pack found only on that link's relays still installs
     * on an account without them, then lists it at once and rereads the installed list.
     */
    suspend fun install(pack: StickerPackFfi): StickerPackFfi {
        val added = installPack(openedFrom[pack.coordinate] ?: pack.coordinate)
        appliedInstalledRead = ++installedReadSequence
        installed = installed.filterNot { it.coordinate == added.coordinate } + added
        reloadInstalled()
        return added
    }

    /**
     * Uninstalls [pack] and drops it from [installed] before rereading, so a failed or stale reread can't keep
     * loading a removed pack's stickers automatically. A failed uninstall leaves the list unchanged.
     */
    suspend fun uninstall(pack: StickerPackFfi) {
        uninstallPack(pack.coordinate)
        appliedInstalledRead = ++installedReadSequence
        installed = installed.filterNot { it.coordinate == pack.coordinate }
        reloadInstalled()
    }

    /** A link to [pack] naming the relays it was found on, so recipients on other relays can open it; null if none. */
    suspend fun shareLink(pack: StickerPackFfi): String? = packShareLink(pack.coordinate)

    /**
     * White Noise's own packs that aren't installed, each fetched through a link naming White Noise's relays so an
     * account without them still sees the packs. The lookups run in parallel so the section appears in one step.
     * Opening one records its link, so its Add installs through the same relays. A pack that can't be fetched is left
     * out, and nothing installs here.
     */
    suspend fun whiteNoisePacks(): List<StickerPackFfi> =
        coroutineScope {
            WhiteNoiseStickerPacks.coordinates
                .filterNot(::isInstalled)
                .map { coordinate ->
                    async { runCatchingCancellable { lookUp(WhiteNoiseStickerPacks.link(coordinate)) }.getOrNull() }
                }.awaitAll()
                .filterNotNull()
        }
}

/**
 * Loads and caches decoded sticker images for one account. MDK keeps no copy of a
 * sticker image, so this keeps them in a byte-bounded in-memory cache, [images], which
 * every account shares. Concurrent requests
 * for one sticker share one download, and a failed load stays failed until [retry],
 * so a broken sticker never re-dials its server from scrolling. A download finishes
 * and is kept even when every caller leaves; [scope] ends with the account.
 * Main-confined.
 */
class StickerAssetCache<I : Any>(
    private val scope: CoroutineScope,
    private val load: suspend (StickerKey) -> LoadedSticker<I>?,
    private val images: StickerImages<I>,
    private val account: String? = null,
) {
    /** A cache with a budget of its own, for a single account. */
    constructor(
        scope: CoroutineScope,
        load: suspend (StickerKey) -> LoadedSticker<I>?,
        maxBytes: Long,
        sizeOf: (I) -> Int,
    ) : this(scope, load, StickerImages(maxBytes, sizeOf))

    private val failures = LinkedHashSet<StickerKey>()
    private val inFlight = HashMap<StickerKey, Deferred<LoadedSticker<I>?>>()

    /** Downloads currently shared by callers; a finished or cancelled download leaves none behind. */
    internal val downloadsInFlight: Int get() = inFlight.size

    /** The decoded image when it is in memory. */
    fun cached(key: StickerKey): LoadedSticker<I>? = images.get(account, key)

    /** Whether the last load of [key] failed. */
    fun hasFailed(key: StickerKey): Boolean = key in failures

    /** The sticker's image, downloading it unless it already failed. */
    suspend fun image(key: StickerKey): LoadedSticker<I>? {
        val cached = images.get(account, key)
        return if (cached != null || key in failures) cached else download(key)
    }

    private suspend fun download(key: StickerKey): LoadedSticker<I>? {
        inFlight[key]?.let { return it.await() }
        // Lazy, so the entry is in place before the download can finish and remove it.
        val download =
            scope.async(start = CoroutineStart.LAZY) {
                loadOrNull(key).also { loaded ->
                    if (loaded != null) images.put(account, key, loaded) else recordFailure(key)
                }
            }
        inFlight[key] = download
        // Also runs when the account's scope is cancelled before the download starts.
        download.invokeOnCompletion { inFlight.remove(key, download) }
        return download.await()
    }

    /** Remembers a failure, forgetting the oldest beyond [MAX_FAILURES] so a long session cannot grow the set. */
    private fun recordFailure(key: StickerKey) {
        failures.remove(key)
        failures.add(key)
        while (failures.size > MAX_FAILURES) failures.remove(failures.first())
    }

    /** Failures currently remembered, for the retention tests. */
    internal val failureCount: Int get() = failures.size

    /** Clears an earlier failure and downloads again, for an explicit tap. */
    suspend fun retry(key: StickerKey): LoadedSticker<I>? {
        failures.remove(key)
        return image(key)
    }

    /** Loads [key]; a failed load returns null so the bubble shows its fallback. Cancellation still propagates. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun loadOrNull(key: StickerKey): LoadedSticker<I>? =
        try {
            load(key)
        } catch (throwable: Throwable) {
            rethrowIfCancellation(throwable)
            null
        }

    private companion object {
        /** Enough for every broken sticker a reader scrolls past; an evicted one is simply tried again. */
        const val MAX_FAILURES = 256
    }
}

/**
 * Decoded sticker images of every account under one byte budget, so a signed-in account that is not in use gives up
 * its stickers to the one that is instead of keeping a budget of its own. Entries are keyed by account: an account
 * never reads an image decoded for another. Main-confined.
 */
class StickerImages<I : Any>(
    private val capacity: Long,
    sizeOf: (I) -> Int,
) {
    private val images =
        ByteSizeLruCache<Pair<String?, StickerKey>, LoadedSticker<I>>(capacity, sizeOf = { sizeOf(it.image) })

    internal fun get(
        account: String?,
        key: StickerKey,
    ): LoadedSticker<I>? = images.get(account to key)

    internal fun put(
        account: String?,
        key: StickerKey,
        image: LoadedSticker<I>,
    ) {
        images.put(account to key, image)
    }

    /** Releases cached images down to [trim]'s share of the budget; shown stickers keep their bitmaps. */
    internal fun trimMemory(trim: PresentationMemoryTrim) {
        images.trimToSize(trim.targetBytes(capacity))
    }

    /** Drops [account]'s images once the account is removed. */
    fun forget(account: String?) {
        images.keysSnapshot().filter { it.first == account }.forEach { images.remove(it) }
    }

    /** Bytes held across every account, for the budget tests. */
    internal fun residentBytes(): Long = images.residentBytes()
}
