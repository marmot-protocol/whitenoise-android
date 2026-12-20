package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import kotlinx.coroutines.CancellationException
import java.io.IOException

internal const val NATIVE_ATTACHMENT_HISTORY_PAGE_LIMIT = 100u

internal data class NativeAttachmentHistoryMatch(
    val target: NativeAttachmentTarget,
    val reference: MediaAttachmentReferenceFfi,
    /** MDK's parser category, the same one its automatic permission is checked against. */
    val category: AttachmentCategoryFfi,
    /** The message's sender and timeline time, so a viewer opened from outside the chat can label the page. */
    val sender: String = "",
    val timelineAt: ULong = 0u,
)

/** Returns an accepted history row only when its display, source, and original index agree. */
@Suppress("ReturnCount") // Each identity guard fails closed before exposing a reference.
internal fun AttachmentEntryFfi.matchingAttachment(
    request: AttachmentTransferRequest,
): NativeAttachmentHistoryMatch? {
    val target = matchingAttachmentTarget(request) ?: return null
    val accepted = attachment as? MediaAttachmentOutcomeFfi.Accepted ?: return null
    return NativeAttachmentHistoryMatch(
        target = target,
        reference = accepted.reference,
        category = category,
        sender = sender,
        timelineAt = timelineAt,
    )
}

/**
 * Searches one stable native history generation. Any mutation or cursor
 * invalidation restarts at the head without mixing generations.
 */
internal suspend fun WhiteNoiseAppState.findNativeAttachment(
    request: AttachmentTransferRequest,
    restartBudget: Int = 1,
): NativeAttachmentHistoryMatch? =
    scanNativeAttachmentHistory(request.accountRef, request.groupIdHex, restartBudget, finish = { null }) {
        { entries -> entries.firstNotNullOfOrNull { it.matchingAttachment(request) } }
    }

/**
 * Resolves multiple attachment requests in one stable native history scan, stopping early once every request matches.
 * Returns null when history kept changing past [restartBudget].
 */
internal suspend fun WhiteNoiseAppState.findNativeAttachments(
    accountRef: String,
    groupIdHex: String,
    requests: List<AttachmentTransferRequest>,
    restartBudget: Int = 1,
): Map<AttachmentTransferRequest, NativeAttachmentHistoryMatch>? {
    if (requests.isEmpty()) return emptyMap()
    val distinct = requests.distinct()
    var found = linkedMapOf<AttachmentTransferRequest, NativeAttachmentHistoryMatch>()
    return scanNativeAttachmentHistory(accountRef, groupIdHex, restartBudget, finish = { found.toMap() }) {
        found = linkedMapOf()
        val visit: (List<AttachmentEntryFfi>) -> Map<AttachmentTransferRequest, NativeAttachmentHistoryMatch>? =
            { entries ->
                for (request in distinct) {
                    if (request !in found) {
                        entries.firstNotNullOfOrNull { it.matchingAttachment(request) }?.let { found[request] = it }
                    }
                }
                found.toMap().takeIf { it.size == distinct.size }
            }
        visit
    }
}

/**
 * The last verified category summary for one started Chat Details owner. The owner's coroutine serializes refreshes
 * and closes the probe when it stops.
 */
internal class SharedAttachmentCategoryProbe(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String,
    private val groupIdHex: String,
) : AutoCloseable {
    private data class Snapshot(
        val version: AttachmentHistoryVersion,
        val categories: Set<AttachmentCategoryFfi>,
    )

    private val runtime by lazy(LazyThreadSafetyMode.NONE) { appState.marmot() }
    private var snapshot: Snapshot? = null

    /** Reuses an unchanged summary and retries a changing history once from the head. */
    @Suppress("MissingUseCall") // A verified version transfers to snapshot; all other versions close in finally.
    suspend fun refresh(): Set<AttachmentCategoryFfi>? =
        (1..2).firstNotNullOfOrNull {
            val version = appState.openAttachmentHistoryVersion(accountRef, groupIdHex, runtime)
            try {
                val previous = snapshot
                if (previous != null && version.changeSince(previous.version) == AttachmentHistoryChangeFfi.UNCHANGED) {
                    previous.categories
                } else {
                    scan(version)?.also { categories ->
                        snapshot = Snapshot(version, categories)
                        runCatching { previous?.version?.close() }
                    }
                }
            } finally {
                if (snapshot?.version !== version) version.close()
            }
        }

    /** Completes once all categories have been found or the verified history is exhausted. */
    private suspend fun scan(version: AttachmentHistoryVersion): Set<AttachmentCategoryFfi>? {
        val found = mutableSetOf<AttachmentCategoryFfi>()
        val read =
            appState.scanNativeAttachmentPages(accountRef, groupIdHex, version, runtime) { entries ->
                entries.forEach { if (it.isSharedAccepted()) found += it.category }
                if (found.containsAll(SHARED_ATTACHMENT_CATEGORIES)) found.toSet() else null
            }
        return when (read) {
            is NativeAttachmentHistoryRead.Found -> read.value
            NativeAttachmentHistoryRead.Complete -> found.toSet()
            NativeAttachmentHistoryRead.Restart -> null
        }
    }

    /** Releases the native version retained by the last successful refresh. */
    override fun close() {
        val previous = snapshot
        snapshot = null
        previous?.version?.close()
    }
}

/** Every category a chat can share; finding all of them ends a presence scan early. */
internal val SHARED_ATTACHMENT_CATEGORIES =
    setOf(
        AttachmentCategoryFfi.IMAGE,
        AttachmentCategoryFfi.VIDEO,
        AttachmentCategoryFfi.AUDIO,
        AttachmentCategoryFfi.FILE,
    )

/** Gallery rows, as opposed to inline emoji artwork and rejected slots. */
internal fun AttachmentEntryFfi.isSharedAccepted(): Boolean =
    role == AttachmentRoleFfi.SHARED &&
        attachment is MediaAttachmentOutcomeFfi.Accepted &&
        category != AttachmentCategoryFfi.REJECTED

/**
 * Runs [start]'s page visitor over one stable generation, restarting at most [restartBudget] times. Each attempt calls
 * [start] afresh so per-generation state resets; the visitor ends the scan early by returning a value, and [finish]
 * supplies the result once history is exhausted.
 */
@Suppress("ReturnCount") // The bounded restart loop returns each terminal native outcome directly.
internal suspend fun <T : Any> WhiteNoiseAppState.scanNativeAttachmentHistory(
    accountRef: String,
    groupIdHex: String,
    restartBudget: Int,
    finish: () -> T?,
    start: () -> (List<AttachmentEntryFfi>) -> T?,
): T? {
    require(restartBudget >= 0)
    repeat(restartBudget + 1) {
        when (val result = scanNativeAttachmentGeneration(accountRef, groupIdHex, start())) {
            is NativeAttachmentHistoryRead.Found -> return result.value
            NativeAttachmentHistoryRead.Complete -> return finish()
            NativeAttachmentHistoryRead.Restart -> Unit
        }
    }
    return null
}

private sealed interface NativeAttachmentHistoryRead<out T> {
    data class Found<T>(
        val value: T,
    ) : NativeAttachmentHistoryRead<T>

    data object Complete : NativeAttachmentHistoryRead<Nothing>

    data object Restart : NativeAttachmentHistoryRead<Nothing>
}

/**
 * Reads one generation of pages against a freshly opened baseline version. Each native result stays owned while
 * marmotIo carries it back, so a cancelled scan closes it (#3718).
 */
private suspend fun <T : Any> WhiteNoiseAppState.scanNativeAttachmentGeneration(
    accountRef: String,
    groupIdHex: String,
    visit: (List<AttachmentEntryFfi>) -> T?,
): NativeAttachmentHistoryRead<T> =
    openAttachmentHistoryVersion(accountRef, groupIdHex).use { baseline ->
        scanNativeAttachmentPages(accountRef, groupIdHex, baseline, visit = visit)
    }

/**
 * Reads pages while retaining [baseline] as the only generation handle.
 * Native handles require lexical close scopes around every outcome.
 */
@Suppress("LongMethod", "NestedBlockDepth", "ReturnCount")
private suspend fun <T : Any> WhiteNoiseAppState.scanNativeAttachmentPages(
    accountRef: String,
    groupIdHex: String,
    baseline: AttachmentHistoryVersion,
    expectedRuntime: MarmotInterface? = null,
    visit: (List<AttachmentEntryFfi>) -> T?,
): NativeAttachmentHistoryRead<T> {
    var cursor: AttachmentHistoryCursor? = null
    try {
        while (true) {
            // Taken out of cursor before the read, so a read cancelled here never leaves it to close twice.
            val previousCursor = cursor
            cursor = null
            val read =
                try {
                    attachmentHistoryIo(expectedRuntime, ::closePageRead) {
                        attachmentHistoryPage(
                            accountRef,
                            groupIdHex,
                            NATIVE_ATTACHMENT_HISTORY_PAGE_LIMIT,
                            previousCursor,
                        )
                    }
                } finally {
                    previousCursor?.close()
                }
            when (read) {
                is AttachmentPageReadFfi.Page -> {
                    val page = read.page
                    val nextCursor = page.nextCursor
                    var transferredNextCursor = false
                    try {
                        if (page.version.changeSince(baseline) != AttachmentHistoryChangeFfi.UNCHANGED) {
                            return NativeAttachmentHistoryRead.Restart
                        }
                        val terminal: NativeAttachmentHistoryRead<T>? =
                            visit(page.entries)?.let { NativeAttachmentHistoryRead.Found(it) }
                                ?: NativeAttachmentHistoryRead.Complete.takeIf { !page.hasMore }
                        if (terminal != null) {
                            val unchanged =
                                attachmentHistoryStillUnchanged(accountRef, groupIdHex, baseline, expectedRuntime)
                            return if (unchanged) {
                                terminal
                            } else {
                                NativeAttachmentHistoryRead.Restart
                            }
                        }
                        cursor =
                            nextCursor
                                ?: throw IOException("native attachment history omitted its next cursor")
                        transferredNextCursor = true
                    } finally {
                        if (!transferredNextCursor) nextCursor?.close()
                        page.version.close()
                    }
                }
                AttachmentPageReadFfi.RestartRequired,
                AttachmentPageReadFfi.CursorMismatch,
                -> return NativeAttachmentHistoryRead.Restart
                AttachmentPageReadFfi.InvalidLimit -> throw IOException("native attachment history rejected limit 100")
            }
        }
    } finally {
        cursor?.close()
    }
}

/** Compares a fresh native version with the retained generation baseline. */
private suspend fun WhiteNoiseAppState.attachmentHistoryStillUnchanged(
    accountRef: String,
    groupIdHex: String,
    baseline: AttachmentHistoryVersion,
    expectedRuntime: MarmotInterface?,
): Boolean =
    openAttachmentHistoryVersion(accountRef, groupIdHex, expectedRuntime).use { current ->
        current.changeSince(baseline) == AttachmentHistoryChangeFfi.UNCHANGED
    }

/** Opens the chat's current history version, closed here if the caller was cancelled before receiving it. */
@Suppress("MissingUseCall") // The caller owns the delivered version.
private suspend fun WhiteNoiseAppState.openAttachmentHistoryVersion(
    accountRef: String,
    groupIdHex: String,
    expectedRuntime: MarmotInterface? = null,
): AttachmentHistoryVersion =
    attachmentHistoryIo(expectedRuntime, AttachmentHistoryVersion::close) {
        attachmentHistoryVersion(accountRef, groupIdHex)
    }

/** Checks a retained reader's runtime on the dispatcher before a page or version crosses the native boundary. */
private suspend fun <T : Any> WhiteNoiseAppState.attachmentHistoryIo(
    expectedRuntime: MarmotInterface?,
    close: (T) -> Unit,
    read: suspend MarmotInterface.() -> T,
): T =
    marmotIoOwned(close) {
        if (expectedRuntime != null && this !== expectedRuntime) {
            throw CancellationException("Attachment history runtime changed")
        }
        read()
    }

/** Closes the native version and cursor of a page read that never reached its caller. */
private fun closePageRead(read: AttachmentPageReadFfi) {
    if (read !is AttachmentPageReadFfi.Page) return
    try {
        read.page.nextCursor?.close()
    } finally {
        read.page.version.close()
    }
}
