package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.GroupRecoveryStatusFfi
import dev.ipf.marmotkit.HistoryNoticeCauseFfi
import dev.ipf.marmotkit.HistoryNoticeFfi
import kotlinx.coroutines.CancellationException

/**
 * Tries every notice id captured when the user tapped Dismiss. A false result
 * means the id was already gone. Returns the first native failure after trying
 * the other ids; coroutine cancellation stops immediately.
 */
@Suppress("TooGenericExceptionCaught") // Independent notice ids can fail independently.
internal suspend fun dismissHistoryNoticeIds(
    ids: List<String>,
    dismiss: suspend (String) -> Boolean,
): Throwable? {
    var firstFailure: Throwable? = null
    ids.forEach { id ->
        try {
            dismiss(id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Throwable) {
            if (firstFailure == null) firstFailure = failure
        }
    }
    return firstFailure
}

/**
 * Whether the first of this status's notice ids is a rejoin notice, the one the card words. The cause lives only in
 * the account's notice list from [read], and a failed advisory read falls back to the general wording.
 */
internal suspend fun GroupRecoveryStatusFfi.firstNoticeRejoined(read: suspend () -> List<HistoryNoticeFfi>): Boolean {
    val first = historyNoticeIds.firstOrNull() ?: return false
    val notices = runCatchingCancellable { read() }.getOrDefault(emptyList())
    return notices.firstOrNull { it.noticeId == first }?.cause == HistoryNoticeCauseFfi.BEFORE_REJOIN
}
