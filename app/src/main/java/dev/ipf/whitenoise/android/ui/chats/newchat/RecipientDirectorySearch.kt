package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.ipf.whitenoise.android.core.RecipientSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One directory search the person asked for. A different query, account or runtime needs a new one. */
internal data class RecipientDirectorySearch(
    val query: String,
    val accountRef: String?,
    val accountIdHex: String,
    val runtimeGeneration: Int,
    val attempt: Int,
)

/** Tags directory results with the request that produced them, so another request never shows them. */
private data class OwnedRecipientDirectoryState(
    val request: RecipientDirectorySearch? = null,
    val state: RecipientUserSearchState = RecipientUserSearchState(),
)

/**
 * Runs [request] once against the public directory. Nothing is sent while it is null, and replacing it or
 * leaving the screen cancels the traversal and closes its native subscription. Following someone does not
 * change the request, so it never sends the query again.
 */
@Composable
internal fun rememberRecipientDirectorySearchState(
    request: RecipientDirectorySearch?,
    source: RecipientSearchSource,
): RecipientUserSearchState {
    val owned by produceState(OwnedRecipientDirectoryState(), request, source) {
        value = OwnedRecipientDirectoryState(request, RecipientUserSearchState(isSearching = request != null))
        if (request != null) {
            runRecipientDirectorySearch(source, request) { value = OwnedRecipientDirectoryState(request, it) }
        }
    }
    return if (owned.request == request) owned.state else RecipientUserSearchState(isSearching = request != null)
}

/** Streams one directory search into [emit] and always ends with a finished or failed state. */
@Suppress("MissingUseCall") // withClosedRecipientSearchSubscription closes the stream.
internal suspend fun runRecipientDirectorySearch(
    source: RecipientSearchSource,
    request: RecipientDirectorySearch,
    emit: (RecipientUserSearchState) -> Unit,
) {
    var latest = RecipientUserSearchState(isSearching = true)

    /** Keeps the newest state so a failure retains the people already found. */
    fun publish(state: RecipientUserSearchState) {
        latest = state
        emit(state)
    }
    try {
        withClosedRecipientSearchSubscription(
            open = { source.openDirectory(request.accountIdHex, request.query) },
            consume = { stream ->
                aggregateRecipientSearchUpdates(stream::nextUpdate, followedAccountIds = emptySet(), emit = ::publish)
            },
        )
        currentCoroutineContext().ensureActive()
        if (latest.isSearching) publish(latest.copy(isSearching = false))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        publish(latest.copy(isSearching = false, failed = true))
    }
}

/**
 * Adds directory results to the on-device matches without duplicates. The directory has the newer profile,
 * while the on-device row keeps the follow state because it is read again after a follow change. Once follows
 * changed since the directory answered, [followsUnchanged] is false and its own follow flags no longer count.
 *
 * MDK stores the profiles a directory search finds, so a later on-device search returns them too. Only people in
 * [listedBefore], the on-device matches when the person asked, count as known; the rest are marked directory-only,
 * also while a Retry has found nobody yet. It is null until the person asks, when everyone on the device is known.
 */
internal fun withDirectoryResults(
    device: List<RecipientSearch.Candidate>,
    directory: List<RecipientSearch.Candidate>,
    followsUnchanged: Boolean = true,
    listedBefore: Set<String>? = null,
): List<RecipientSearch.Candidate> {
    if (directory.isEmpty() && listedBefore == null) return device
    val known = listedBefore ?: device.mapTo(HashSet()) { it.accountIdHex }
    val rows = device.associateByTo(LinkedHashMap()) { it.accountIdHex }
    for (row in directory) {
        val following = rows[row.accountIdHex]?.isFollowing ?: (followsUnchanged && row.isFollowing)
        rows[row.accountIdHex] = row.copy(isFollowing = following, isLookedUp = true)
    }
    return rows.values.map { it.copy(isDirectoryOnly = it.accountIdHex !in known) }
}
