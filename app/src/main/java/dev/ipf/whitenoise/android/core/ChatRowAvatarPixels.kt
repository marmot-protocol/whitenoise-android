package dev.ipf.whitenoise.android.core

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import kotlinx.coroutines.CompletableDeferred
import java.net.URI
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.min

/**
 * Row-sized copies of stored avatars, so a chat row can draw its picture on the first frame it is visible. The
 * shared avatar cache keeps full decodes of up to 512px and fits about sixteen of them; a row draws at most
 * [edgePx] pixels, so this budget holds every row of an ordinary list. Entries use the shared cache's stored keys and
 * follow its lifecycle: clearing or retiring stored keys there drops them here as well. Images are never recycled,
 * because a row may still be drawing one.
 */
internal object ChatRowAvatarPixels {
    private const val MAX_BYTES = 20 * 1024 * 1024
    private const val HEAP_SHARE = 12
    private const val BYTES_PER_PIXEL = 4

    private val lock = Any()
    private val budgetBytes = min(MAX_BYTES.toLong(), Runtime.getRuntime().maxMemory() / HEAP_SHARE).toInt()
    private val entries = RowAvatarLru(budgetBytes.toLong())
    private val waiters = HashMap<String, MutableList<CompletableDeferred<Unit>>>()
    private val residentImages = Collections.newSetFromMap(WeakHashMap<ImageBitmap, Boolean>())
    private var epoch = 0L

    internal class Entry(
        val image: ImageBitmap,
        val edgePx: Int,
        val animated: Boolean? = null,
    ) {
        val bytes: Long =
            image
                .asAndroidBitmap()
                .byteCount
                .toLong()
                .coerceAtLeast(1)
    }

    /** The row-sized pixels held for [key], when they were prepared for rows at least [edgePx] wide. */
    fun get(
        key: String,
        edgePx: Int,
    ): ImageBitmap? = synchronized(lock) { entries.get(key) }?.takeIf { it.edgePx >= edgePx }?.image

    /** True without refreshing recency, so a background fill can skip pixels already held. */
    fun contains(
        key: String,
        edgePx: Int,
    ): Boolean = synchronized(lock) { entries.peek(key) }?.let { it.edgePx >= edgePx } == true

    /** Known animation classification retained with the row copy after the full cache evicts it. */
    fun cachedAnimationClassification(key: String): Boolean? = synchronized(lock) { entries.peek(key)?.animated }

    /** Marks [keys] as recently used, least important first, so capacity eviction drops the farthest rows. */
    fun touch(keysLeastImportantFirst: List<String>) {
        synchronized(lock) { keysLeastImportantFirst.forEach(entries::get) }
    }

    /** True when [image] came from this tier rather than a full decode, so it never stands in for full pixels. */
    fun isRowCopy(image: ImageBitmap?): Boolean = image != null && synchronized(lock) { image in residentImages }

    /** The number of row-sized pictures this budget holds at [edgePx]. */
    fun capacity(edgePx: Int): Int = (budgetBytes / (edgePx.toLong() * edgePx * BYTES_PER_PIXEL)).toInt()

    /** Captured before a fill starts; a clear, retirement or memory trim in between rejects the fill's [put]. */
    fun epoch(): Long = synchronized(lock) { epoch }

    /**
     * Publishes [entry] for [key] unless the tier was cleared since [capturedEpoch]. [rowCopy] is false when
     * [entry]'s image is the full decode itself, already no larger than a row, so it may still stand in for full
     * pixels elsewhere.
     */
    fun put(
        key: String,
        entry: Entry,
        capturedEpoch: Long,
        rowCopy: Boolean = true,
    ): Boolean {
        val woken =
            synchronized(lock) {
                if (capturedEpoch != epoch) return false
                entries.put(key, entry)
                if (rowCopy) residentImages.add(entry.image)
                waiters.remove(key)
            }
        woken?.forEach { it.complete(Unit) }
        return true
    }

    /** Waits, without reading or decoding anything, until row pixels for [key] are published. */
    suspend fun await(
        key: String,
        edgePx: Int,
    ): ImageBitmap {
        while (true) {
            val waiter = CompletableDeferred<Unit>()
            val image =
                synchronized(lock) {
                    entries.get(key)?.takeIf { it.edgePx >= edgePx }?.image
                        ?: run {
                            waiters.getOrPut(key) { mutableListOf() }.add(waiter)
                            null
                        }
                }
            if (image != null) return image
            try {
                waiter.await()
            } finally {
                synchronized(lock) {
                    waiters[key]?.let { list ->
                        list.remove(waiter)
                        if (list.isEmpty()) waiters.remove(key)
                    }
                }
            }
        }
    }

    /**
     * Drops the stored keys [retired] picks, as the shared cache does, and rejects fills that started before. Waiters
     * re-read and keep waiting for their own owner to cancel them.
     */
    fun evictStoredAvatars(retired: (String) -> Boolean) {
        val woken =
            synchronized(lock) {
                epoch++
                entries.removeIf(retired)
                waiters.values.flatten().also { waiters.clear() }
            }
        woken.forEach { it.complete(Unit) }
    }

    /** Trims to [trim]'s target and rejects fills that started before, so a fill in progress cannot undo the trim. */
    fun trimMemory(trim: PresentationMemoryTrim) {
        synchronized(lock) {
            epoch++
            entries.trimTo(trim.targetBytes(budgetBytes.toLong()))
        }
    }
}

/** A byte-budgeted LRU whose [peek] leaves recency alone. Callers synchronize. */
internal class RowAvatarLru(
    private val maxBytes: Long,
) {
    private val order = LinkedHashMap<String, ChatRowAvatarPixels.Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val index = HashMap<String, ChatRowAvatarPixels.Entry>()
    private var bytes = 0L

    fun get(key: String): ChatRowAvatarPixels.Entry? = order[key]

    fun peek(key: String): ChatRowAvatarPixels.Entry? = index[key]

    fun put(
        key: String,
        entry: ChatRowAvatarPixels.Entry,
    ) {
        order.put(key, entry)?.let { bytes -= it.bytes }
        index[key] = entry
        bytes += entry.bytes
        trimTo(maxBytes)
    }

    fun removeIf(retired: (String) -> Boolean) {
        val iterator = order.entries.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            if (retired(next.key)) {
                bytes -= next.value.bytes
                index.remove(next.key)
                iterator.remove()
            }
        }
    }

    fun trimTo(target: Long) {
        val iterator = order.entries.iterator()
        while (bytes > target && iterator.hasNext()) {
            val next = iterator.next()
            bytes -= next.value.bytes
            index.remove(next.key)
            iterator.remove()
        }
    }

    private companion object {
        const val INITIAL_CAPACITY = 64
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * A square row-sized copy of [source]: its centre, as rows crop it, at most [edgePx] on each side, so every copy costs
 * the tier at most edgePx² pixels. Large sources are halved first so they do not alias. Returns [source] itself when
 * it is already such a square; never recycles it.
 */
internal fun rowSizedAvatar(
    source: Bitmap,
    edgePx: Int,
): Bitmap {
    val side = min(source.width, source.height)
    if (source.width == source.height && side <= edgePx && source.config == Bitmap.Config.ARGB_8888) return source
    var current = if (source.config == Bitmap.Config.ARGB_8888) source else source.copy(Bitmap.Config.ARGB_8888, false)
    if (current.width != current.height) {
        val centre = Bitmap.createBitmap(current, (current.width - side) / 2, (current.height - side) / 2, side, side)
        current = current.replacedBy(centre, source)
    }
    while (current.width / 2 >= edgePx) {
        val half = current.width / 2
        current = current.replacedBy(Bitmap.createScaledBitmap(current, half, half, true), source)
    }
    if (current.width > edgePx) {
        current = current.replacedBy(Bitmap.createScaledBitmap(current, edgePx, edgePx, true), source)
    }
    return current
}

/** [next], recycling this intermediate copy unless it is [source] or [next] itself. */
private fun Bitmap.replacedBy(
    next: Bitmap,
    source: Bitmap,
): Bitmap {
    if (this !== source && this !== next) recycle()
    return next
}

/** [rowSizedAvatar] for a cached image, which stays owned by its cache. */
internal fun rowSizedAvatar(
    source: ImageBitmap,
    edgePx: Int,
): ImageBitmap {
    val bitmap = source.asAndroidBitmap()
    val sized = rowSizedAvatar(bitmap, edgePx)
    return if (sized === bitmap) source else sized.asImageBitmap()
}

/** What an inbound link says about a chat: not a chat link, a chat link with an unusable id, or a group id. */
sealed interface ChatLinkParse {
    data object NotChatLink : ChatLinkParse

    data object Malformed : ChatLinkParse

    data class Valid(
        val groupIdHex: String,
    ) : ChatLinkParse
}

/**
 * Parses `marmot://chat/<group-id>` and the flavor-scheme form (#3658).
 *
 * The group id is the MLS group id in hex, compared lowercase everywhere else, so an upper-case link is
 * normalized rather than rejected. Anything else after `chat` is malformed, so a bad link can never open a
 * different conversation.
 */
object ChatLink {
    private const val CHAT_HOST = "chat"

    // MDK accepts chosen group ids of 1 to 255 bytes; created groups use 16.
    private const val MAX_GROUP_ID_BYTES = 255
    private val HEX = Regex("^[0-9a-f]+$")

    /** The canonical link for a chat, in the form [parse] reads back; shared from chat details (#3658). */
    fun uri(groupIdHex: String): String = "${ProfileLink.MARMOT_SCHEME}://$CHAT_HOST/${groupIdHex.lowercase()}"

    /** Whether [raw] is a chat link, valid or malformed, rather than a profile or other link the app reads (#4186). */
    fun isChatLink(raw: String?): Boolean = raw != null && parse(raw) != ChatLinkParse.NotChatLink

    fun parse(raw: String): ChatLinkParse {
        val trimmed = raw.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull()
        return when {
            uri == null -> if (looksLikeChatLink(trimmed)) ChatLinkParse.Malformed else ChatLinkParse.NotChatLink
            uri.scheme?.lowercase() !in ProfileLink.PROFILE_SCHEMES -> ChatLinkParse.NotChatLink
            else -> parseRoute(uri)
        }
    }

    private fun parseRoute(uri: URI): ChatLinkParse {
        val segments = routeSegments(uri)
        if (!segments.firstOrNull().equals(CHAT_HOST, ignoreCase = true)) return ChatLinkParse.NotChatLink
        val groupIdHex = segments.drop(1).singleOrNull()?.lowercase()
        val plainAuthority = uri.isOpaque || (uri.userInfo == null && uri.port == -1)
        return if (plainAuthority && groupIdHex != null && isGroupIdHex(groupIdHex)) {
            ChatLinkParse.Valid(groupIdHex)
        } else {
            ChatLinkParse.Malformed
        }
    }

    private fun routeSegments(uri: URI): List<String> =
        if (uri.isOpaque) {
            uri.rawSchemeSpecificPart
                .orEmpty()
                .substringBefore('?')
                .split('/')
                .filter(String::isNotEmpty)
        } else {
            listOfNotNull(uri.host) +
                uri.rawPath
                    .orEmpty()
                    .split('/')
                    .filter(String::isNotEmpty)
        }

    /** A link that names the chat route but is not a parseable URI, such as one with a space in its id. */
    private fun looksLikeChatLink(value: String): Boolean {
        val scheme = value.substringBefore(':', missingDelimiterValue = "").lowercase()
        val route = value.substringAfter(':').trimStart('/')
        return scheme in ProfileLink.PROFILE_SCHEMES &&
            route.startsWith(CHAT_HOST, ignoreCase = true) &&
            route.getOrNull(CHAT_HOST.length).let { it == null || it == '/' || it == '?' || it == '#' }
    }

    private fun isGroupIdHex(value: String): Boolean {
        val evenLengthWithinLimit = value.length % 2 == 0 && value.length <= MAX_GROUP_ID_BYTES * 2
        return evenLengthWithinLimit && HEX.matches(value)
    }
}

/** Which account a chat link opens in, given every account that holds the group. */
sealed interface ChatLinkDestination {
    data object NotFound : ChatLinkDestination

    data class Open(
        val accountRef: String,
    ) : ChatLinkDestination

    data class Choose(
        val accountRefs: List<String>,
    ) : ChatLinkDestination
}

/** The active account wins when it holds the chat; one other holder opens directly; several ask. */
fun resolveChatLinkDestination(
    holders: List<String>,
    activeAccountRef: String?,
): ChatLinkDestination =
    when {
        holders.isEmpty() -> ChatLinkDestination.NotFound
        activeAccountRef != null && activeAccountRef in holders -> ChatLinkDestination.Open(activeAccountRef)
        holders.size == 1 -> ChatLinkDestination.Open(holders.single())
        else -> ChatLinkDestination.Choose(holders)
    }
