package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentPageFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import java.io.IOException

/** The route reads MDK's local index, never the bounded conversation window or raw messages. */
internal interface GroupAttachmentReader {
    /** Reads at most 100 original slots, including rejected slots, in canonical order. */
    suspend fun page(cursor: AttachmentHistoryCursor?): AttachmentPageReadFfi

    /** Reads an authoritative change marker without loading attachments. */
    suspend fun version(): AttachmentHistoryVersion
}

/** Transient rendering state; only native cursor/version handles determine pagination and validity. */
internal data class GroupAttachmentState(
    val entries: List<AttachmentEntryFfi> = emptyList(),
    val loading: Boolean = true,
    val failed: Boolean = false,
    val hasMore: Boolean = false,
    val initialized: Boolean = false,
)

/**
 * Owns one screen's loaded native pages. Calls serialize so cursors cannot be consumed twice. The
 * initial version remains the baseline until a refresh, including after later pages and exhaustion.
 * Closing fences late callbacks immediately and defers borrowed-handle disposal until the call ends.
 */
internal class GroupAttachmentPager(
    private val reader: GroupAttachmentReader,
    isCurrent: () -> Boolean = { true },
) : AttachmentHistoryPager<AttachmentHistoryCursor, AttachmentHistoryVersion, AttachmentEntryFfi, Pair<String, UInt>>(
        isCurrent = isCurrent,
        slotKey = AttachmentEntryFfi::slotKey,
        changeSince = AttachmentHistoryVersion::changeSince,
        readPage = { cursor ->
            when (val read = reader.page(cursor)) {
                is AttachmentPageReadFfi.Page ->
                    read.page.let { AttachmentPageOutcome.Page(it.entries, it.version, it.nextCursor, it.hasMore) }
                AttachmentPageReadFfi.RestartRequired -> AttachmentPageOutcome.RestartRequired
                AttachmentPageReadFfi.CursorMismatch -> AttachmentPageOutcome.CursorMismatch
                AttachmentPageReadFfi.InvalidLimit -> AttachmentPageOutcome.InvalidLimit
            }
        },
        readVersion = reader::version,
    ) {
    var state by mutableStateOf(GroupAttachmentState())
        private set

    // Keep the baseline across an additions refresh so a racing deletion stops tail-seeking.
    override val keepBaselineOnAdditions = true
    override val holdDuringChange = false

    /**
     * Reads [slots] from MDK's attachment history with this owner's reader but none of its rows or cursor, which a
     * refresh empties and a restart cuts to the first page, and returns [project] of the entries found. Stops at the
     * page that completes the set. The read's version is held through [project] and compared again afterwards, so a
     * removal during the projection counts like one between pages: it restarts the read once from the head, and a
     * history that keeps changing fails rather than returning a slot that is gone. Additions never remove a slot, so
     * they don't restart it.
     */
    internal suspend fun <T : Any> projectSlots(
        slots: Set<Pair<String, UInt>>,
        project: suspend (List<AttachmentEntryFfi>) -> T,
    ): T {
        repeat(SLOT_READ_ATTEMPTS) { reader.readSlots(slots, ::checkCurrent, project)?.let { return it } }
        throw IOException("Attachment history changed during the slot read")
    }

    override fun publishState() {
        state =
            GroupAttachmentState(
                entries = work.entries,
                loading = work.loading,
                failed = work.failure != null,
                hasMore = work.hasMore,
                initialized = work.initialized,
            )
    }
}

/** A slot read gets one fresh start after a removal before it gives up. */
private const val SLOT_READ_ATTEMPTS = 2

/** Where one page leaves a slot read: start over, finished, or continue from a cursor. */
private sealed interface SlotRead {
    data object Restart : SlotRead

    data object Done : SlotRead

    class More(
        val cursor: AttachmentHistoryCursor,
    ) : SlotRead
}

/**
 * One stable-generation read of [slots] from the head, projected while its version is still held, or null when a
 * removal invalidated it. Every cursor and version handle it receives is closed before it returns.
 */
private suspend fun <T : Any> GroupAttachmentReader.readSlots(
    slots: Set<Pair<String, UInt>>,
    checkCurrent: suspend () -> Unit,
    project: suspend (List<AttachmentEntryFfi>) -> T,
): T? {
    checkCurrent()
    val baseline = version()
    val found = mutableMapOf<Pair<String, UInt>, AttachmentEntryFfi>()
    var cursor: AttachmentHistoryCursor? = null
    try {
        while (true) {
            val previous = cursor
            cursor = null
            val read =
                try {
                    page(previous)
                } finally {
                    previous?.close()
                }
            val step =
                when (read) {
                    is AttachmentPageReadFfi.Page -> read.page.readSlotPage(slots, baseline, found, checkCurrent)
                    AttachmentPageReadFfi.RestartRequired, AttachmentPageReadFfi.CursorMismatch -> SlotRead.Restart
                    AttachmentPageReadFfi.InvalidLimit -> throw IOException("Attachment page limit rejected")
                }
            when (step) {
                SlotRead.Restart -> return null
                SlotRead.Done -> return projectUnchanged(found.values.toList(), baseline, checkCurrent, project)
                is SlotRead.More -> cursor = step.cursor
            }
        }
    } finally {
        cursor?.close()
        baseline.close()
    }
}

/** [project] of [entries], or null when a removal landed after [baseline] while it ran or the history was read. */
private suspend fun <T : Any> GroupAttachmentReader.projectUnchanged(
    entries: List<AttachmentEntryFfi>,
    baseline: AttachmentHistoryVersion,
    checkCurrent: suspend () -> Unit,
    project: suspend (List<AttachmentEntryFfi>) -> T,
): T? {
    val projected = project(entries)
    val change = version().use { it.changeSince(baseline) }
    checkCurrent()
    return projected.takeIf { change != AttachmentHistoryChangeFfi.RESTART_REQUIRED }
}

/** Adds this page's [slots] to [found]; only a returned [SlotRead.More] keeps the page's next cursor open. */
private suspend fun AttachmentPageFfi.readSlotPage(
    slots: Set<Pair<String, UInt>>,
    baseline: AttachmentHistoryVersion,
    found: MutableMap<Pair<String, UInt>, AttachmentEntryFfi>,
    checkCurrent: suspend () -> Unit,
): SlotRead {
    var kept = false
    try {
        checkCurrent()
        val step =
            if (version.changeSince(baseline) == AttachmentHistoryChangeFfi.RESTART_REQUIRED) {
                SlotRead.Restart
            } else {
                entries.filter { it.slotKey() in slots }.associateByTo(found) { it.slotKey() }
                if (found.size == slots.size || !hasMore) {
                    SlotRead.Done
                } else {
                    SlotRead.More(nextCursor ?: throw IOException("Attachment page omitted its cursor"))
                }
            }
        kept = step is SlotRead.More
        return step
    } finally {
        if (!kept) nextCursor?.close()
        version.close()
    }
}

/** Original slot identity also preserves rejected slots without renumbering accepted attachments. */
internal fun AttachmentEntryFfi.slotKey(): Pair<String, UInt> =
    messageIdHex to
        when (val outcome = attachment) {
            is MediaAttachmentOutcomeFfi.Accepted -> outcome.attachmentIndex
            is MediaAttachmentOutcomeFfi.Rejected -> outcome.attachmentIndex
        }
