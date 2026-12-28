package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountAttachmentCursor
import dev.ipf.marmotkit.AccountAttachmentEntryFfi
import dev.ipf.marmotkit.AccountAttachmentPageReadFfi
import dev.ipf.marmotkit.AccountAttachmentVersion
import dev.ipf.marmotkit.AttachmentHistoryChangeFfi

/** Native page reads a visible batch may consume before it returns its last continuation. */
internal const val ACCOUNT_ATTACHMENT_BATCH_PAGES = 4

/** Admitted items after which a batch stops early, so a broad view never reads its whole page budget. */
internal const val ACCOUNT_ATTACHMENT_BATCH_TARGET = 30

/** Original slots per native read; MDK visits at most this many plus one look-ahead slot. */
internal const val ACCOUNT_ATTACHMENT_PAGE_LIMIT = 100u

/** The library reads MDK's account attachment index, never per-chat timelines or message bodies. */
internal interface AccountAttachmentReader {
    /** Reads at most [ACCOUNT_ATTACHMENT_PAGE_LIMIT] original slots after [cursor], newest first. */
    suspend fun page(cursor: AccountAttachmentCursor?): AccountAttachmentPageReadFfi

    /** Reads a constant-work change token without loading attachments. */
    suspend fun version(): AccountAttachmentVersion
}

/** Why the library cannot show more rows; each needs a different recovery. */
internal enum class AccountAttachmentFailure {
    /** A read failed or the cursor owner changed; retrying reads again from where it stopped. */
    READ,

    /** MDK rejected the filters themselves, so retrying the same query cannot succeed. */
    QUERY,
}

/**
 * Transient rendering state. Only admitted entries are kept; the native cursor and version decide
 * pagination and validity. [nextExpiry] is the earliest retention deadline the loaded pages reported.
 * [resuming] holds while a returning session rereads the rows an earlier session had loaded, so the
 * screen can wait for all of them before restoring its scroll position. [emptyBatches] counts the
 * consecutive batches that admitted no row, so the screen can stop reading a sparse filter on its own,
 * and [batches] increases with every finished batch, so the screen can react to one it never saw load.
 */
internal data class AccountAttachmentState(
    val entries: List<AccountAttachmentEntryFfi> = emptyList(),
    val loading: Boolean = true,
    val failure: AccountAttachmentFailure? = null,
    val hasMore: Boolean = false,
    val initialized: Boolean = false,
    val nextExpiry: ULong? = null,
    val resuming: Boolean = false,
    val emptyBatches: Int = 0,
    val batches: Int = 0,
)

/**
 * Owns one library session's native pages (#2000). Calls serialize so a cursor is never consumed
 * twice. Each visible batch reads at most [ACCOUNT_ATTACHMENT_BATCH_PAGES] pages and keeps the last
 * continuation, since a selective filter can return empty pages that are not exhaustion. The first
 * page's version stays the baseline: additions reload from the head as far as the old tail, and a
 * destructive change discards every loaded row. Closing fences late callbacks and releases handles
 * once any in-flight read returns. A session for a query the user is returning to starts with
 * [resumeCount], the rows the earlier session had loaded, and rereads that far from the head; it keeps
 * no native handle from the earlier session. While a change rereads the loaded range, the published
 * state keeps the previous rows until the reread completes or fails, so the screen never drops to an
 * empty list and loses its scroll position over an unrelated addition.
 */
internal class AccountAttachmentPager(
    reader: AccountAttachmentReader,
    admits: (AccountAttachmentEntryFfi) -> Boolean,
    resumeCount: Int = 0,
    isCurrent: () -> Boolean = { true },
) : AttachmentHistoryPager<
        AccountAttachmentCursor,
        AccountAttachmentVersion,
        AccountAttachmentEntryFfi,
        Triple<String, String, UInt>,
    >(
        isCurrent = isCurrent,
        slotKey = AccountAttachmentEntryFfi::slotKey,
        changeSince = AccountAttachmentVersion::changeSince,
        readPage = { cursor ->
            when (val read = reader.page(cursor)) {
                is AccountAttachmentPageReadFfi.Page ->
                    read.page.let { p ->
                        AttachmentPageOutcome.Page(
                            p.entries,
                            p.version,
                            p.nextCursor,
                            p.nextCursor != null,
                            p.nextExpiry,
                        )
                    }
                AccountAttachmentPageReadFfi.RestartRequired -> AttachmentPageOutcome.RestartRequired
                AccountAttachmentPageReadFfi.CursorMismatch -> AttachmentPageOutcome.CursorMismatch
                AccountAttachmentPageReadFfi.InvalidQuery -> AttachmentPageOutcome.InvalidQuery
                AccountAttachmentPageReadFfi.InvalidLimit -> AttachmentPageOutcome.InvalidLimit
            }
        },
        readVersion = reader::version,
        initialRestoreCount = resumeCount,
    ) {
    /** What the screen shows; it lags [work] while a change reread is held back. */
    var state by mutableStateOf(AccountAttachmentState(resuming = resumeCount > 0))
        private set

    override val keepBaselineOnAdditions = false
    override val admitsEntry = admits
    override val heldRowChanges =
        setOf(AttachmentHistoryChangeFfi.ADDITIONS, AttachmentHistoryChangeFfi.RESTART_REQUIRED)

    /** Reads up to the batch's page budget, stopping early once enough rows were admitted. */
    override suspend fun readStep() {
        val before = work.entries.size
        var pages = 0
        do {
            readNext()
            pages++
        } while (
            work.hasMore &&
            pages < ACCOUNT_ATTACHMENT_BATCH_PAGES &&
            work.entries.size - before < ACCOUNT_ATTACHMENT_BATCH_TARGET
        )
        val empty = work.entries.size == before
        work = work.copy(emptyBatches = if (empty) work.emptyBatches + 1 else 0, batches = work.batches + 1)
    }

    override fun publishState() {
        state =
            AccountAttachmentState(
                entries = work.entries,
                loading = work.loading,
                failure = work.failure,
                hasMore = work.hasMore,
                initialized = work.initialized,
                nextExpiry = work.nextExpiry,
                resuming = work.resuming,
                emptyBatches = work.emptyBatches,
                batches = work.batches,
            )
    }
}

/** Account-wide slot identity: the same message slot can only come from one group. */
internal fun AccountAttachmentEntryFfi.slotKey(): Triple<String, String, UInt> =
    entry.slotKey().let { (messageId, index) -> Triple(groupIdHex, messageId, index) }
