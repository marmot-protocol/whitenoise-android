package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProduceStateScope
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.SearchUpdateTriggerFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserSearchUpdateFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.rethrowIfCancellation
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.time.TimeSource

internal data class RecipientUserSearchState(
    val candidates: List<RecipientSearch.Candidate> = emptyList(),
    val isSearching: Boolean = false,
    val isIncomplete: Boolean = false,
    val failed: Boolean = false,
    /** The account's whole follow list, so local contacts can be flagged too. */
    val followedAccountIds: Set<String> = emptySet(),
)

/** Identifies the query and account relationship snapshot owned by one search producer. */
internal data class RecipientSearchRequestKey(
    val query: String,
    val activeAccountRef: String?,
    val activeAccountIdHex: String?,
    val relationshipRevision: Long,
    val retryKey: Int = 0,
    val runtimeGeneration: Int = 0,
)

internal data class RecipientSearchProgress(
    val isIncomplete: Boolean = false,
    val failed: Boolean = false,
    val completed: Boolean = false,
)

internal fun RecipientSearchProgress.withTrigger(trigger: SearchUpdateTriggerFfi): RecipientSearchProgress =
    when (trigger) {
        is SearchUpdateTriggerFfi.RadiusTimeout,
        is SearchUpdateTriggerFfi.RadiusTruncated,
        -> copy(isIncomplete = true)
        is SearchUpdateTriggerFfi.Error -> copy(failed = true)
        SearchUpdateTriggerFfi.SearchCompleted -> copy(completed = true)
        else -> this
    }

internal suspend fun loadRecipientSearchFollowIds(load: suspend () -> List<String>): Set<String> =
    runCatching { load() }
        .fold(
            onSuccess = { ids -> ids.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) } },
            onFailure = { error ->
                rethrowIfCancellation(error)
                emptySet()
            },
        )

/** Rejects a value returned after the owning query or account coroutine was cancelled. */
internal suspend fun <T> awaitCurrentRecipientSearchValue(load: suspend () -> T): T {
    val value = load()
    currentCoroutineContext().ensureActive()
    return value
}

/** Emits cache hits immediately and replaces each identity before re-ranking later search updates. */
internal suspend fun aggregateRecipientSearchUpdates(
    nextUpdate: suspend () -> UserSearchUpdateFfi?,
    followedAccountIds: Set<String>,
    emit: (RecipientUserSearchState) -> Unit,
) {
    val aggregate = LinkedHashMap<String, UserDirectorySearchResultFfi>()
    var progress = RecipientSearchProgress()
    while (!progress.completed) {
        val update = awaitCurrentRecipientSearchValue(nextUpdate) ?: break
        for (result in update.newResults + update.updatedResults) {
            aggregate[result.accountIdHex.trim().lowercase(Locale.ROOT)] = result
        }
        progress = progress.withTrigger(update.trigger)
        val snapshot = aggregate.values.toList()
        val candidates =
            withContext(Dispatchers.Default) {
                RecipientSearch.discoveredCandidates(snapshot)
            }
        emit(
            RecipientUserSearchState(
                candidates = candidates,
                isSearching = !progress.completed,
                isIncomplete = progress.isIncomplete,
                failed = progress.failed,
                followedAccountIds = followedAccountIds,
            ),
        )
    }
}

/** Runs one native search subscription and closes it even when its owner is replaced or cancelled. */
internal suspend fun <T : AutoCloseable, R> withClosedRecipientSearchSubscription(
    open: suspend () -> T,
    consume: suspend (T) -> R,
): R {
    val subscription = open()
    val consumption =
        runCatching {
            currentCoroutineContext().ensureActive()
            consume(subscription)
        }
    val closeFailure =
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { subscription.close() }.exceptionOrNull()
        }
    val primaryFailure = consumption.exceptionOrNull()
    if (primaryFailure != null) {
        closeFailure?.let(primaryFailure::addSuppressed)
        throw primaryFailure
    }
    closeFailure?.let { throw it }
    return consumption.getOrThrow()
}

/** Tags a produced search state with its [requestKey] so keystroke transitions never expose stale candidates. */
internal data class OwnedRecipientSearchState(
    val requestKey: RecipientSearchRequestKey? = null,
    val state: RecipientUserSearchState = RecipientUserSearchState(),
)

/**
 * Resolves the state for [requestKey] synchronously during composition, dropping prior-query candidates
 * immediately whenever [owned] belongs to an earlier request while preserving followed IDs across keystrokes.
 */
internal fun resolveRecipientSearchState(
    owned: OwnedRecipientSearchState,
    requestKey: RecipientSearchRequestKey,
    activeSearch: Boolean,
): RecipientUserSearchState =
    if (owned.requestKey == requestKey) {
        owned.state
    } else {
        RecipientUserSearchState(
            isSearching = activeSearch,
            followedAccountIds = carriedFollowedAccountIds(owned, requestKey, activeSearch),
        )
    }

/**
 * Followed IDs from [owned] that still hold for [requestKey]: only for an active search on the same account,
 * runtime and relationship revision, so a follow change never shows the previous list's badges.
 */
internal fun carriedFollowedAccountIds(
    owned: OwnedRecipientSearchState,
    requestKey: RecipientSearchRequestKey,
    activeSearch: Boolean,
): Set<String> {
    val previous = owned.requestKey ?: return emptySet()
    val sameFollows =
        activeSearch &&
            previous.activeAccountRef == requestKey.activeAccountRef &&
            previous.activeAccountIdHex == requestKey.activeAccountIdHex &&
            previous.relationshipRevision == requestKey.relationshipRevision &&
            previous.runtimeGeneration == requestKey.runtimeGeneration
    return if (sameFollows) owned.state.followedAccountIds else emptySet()
}

/**
 * Searches the public profiles already on this device for a name or NIP-05 query. It runs while the person
 * types, so it must never reach the network; [rememberRecipientDirectorySearchState] does that on request.
 * Replacing the query, account or runtime rejects a late result, and Android persists nothing it finds.
 */
@Composable
internal fun rememberRecipientUserSearchState(
    query: String,
    appState: WhiteNoiseAppState,
    retryKey: Int = 0,
    clock: TimeSource = TimeSource.Monotonic,
): State<RecipientUserSearchState> {
    val trimmed = query.trim()
    val activeAccountRef = appState.activeAccountRef
    val activeAccountIdHex = appState.activeAccount?.accountIdHex
    val requestKey =
        RecipientSearchRequestKey(
            query = trimmed,
            activeAccountRef = activeAccountRef,
            activeAccountIdHex = activeAccountIdHex,
            relationshipRevision = appState.relationshipRevision,
            retryKey = retryKey,
            runtimeGeneration = appState.runtimeGeneration,
        )
    val source = rememberRecipientSearchSource(appState)
    val follows = rememberRecipientSearchFollows(appState)
    val activeSearch =
        trimmed.isNotEmpty() &&
            usesRecipientDirectorySearch(trimmed, appState::accountIdHexForMention) &&
            activeAccountRef != null &&
            activeAccountIdHex != null &&
            follows != null
    val typingPause =
        remember(activeAccountRef, activeAccountIdHex, appState.runtimeGeneration, clock) { SearchTypingPause(clock) }
    val rawState =
        key(activeAccountRef, activeAccountIdHex, appState.runtimeGeneration) {
            produceState(initialValue = OwnedRecipientSearchState(), key1 = requestKey) {
                runRecipientUserSearch(source, requestKey, activeSearch, follows, typingPause)
            }
        }
    return remember(rawState, requestKey, activeSearch) {
        derivedStateOf { resolveRecipientSearchState(rawState.value, requestKey, activeSearch) }
    }
}

/** Executes one debounced, request-tagged on-device search inside [ProduceStateScope]. */
private suspend fun ProduceStateScope<OwnedRecipientSearchState>.runRecipientUserSearch(
    source: RecipientSearchSource,
    requestKey: RecipientSearchRequestKey,
    activeSearch: Boolean,
    follows: RecipientSearchFollows?,
    typingPause: SearchTypingPause,
) {
    val trimmed = requestKey.query
    val activeAccountIdHex = requestKey.activeAccountIdHex
    val pauseMillis = typingPause.recipientMillisBefore(trimmed)
    if (!activeSearch || activeAccountIdHex == null || follows == null) {
        value = OwnedRecipientSearchState(requestKey, RecipientUserSearchState())
        return
    }
    // Pending before the pause elapses, not after — otherwise a query with
    // no local matches reads as a completed empty search while it waits.
    val pending =
        RecipientUserSearchState(
            isSearching = true,
            followedAccountIds = carriedFollowedAccountIds(value, requestKey, activeSearch),
        )
    value = OwnedRecipientSearchState(requestKey, pending)
    follows.prefetch()
    delay(pauseMillis)
    try {
        val followedIds = awaitCurrentRecipientSearchValue { follows.await() }
        value = OwnedRecipientSearchState(requestKey, value.state.copy(followedAccountIds = followedIds))
        val rows =
            awaitCurrentRecipientSearchValue {
                typingPause.measureDeviceSearch { source.searchDevice(activeAccountIdHex, trimmed) }
            }
        val candidates = withContext(Dispatchers.Default) { RecipientSearch.discoveredCandidates(rows) }
        value =
            OwnedRecipientSearchState(
                requestKey,
                RecipientUserSearchState(candidates = candidates, followedAccountIds = followedIds),
            )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        value = OwnedRecipientSearchState(requestKey, value.state.copy(isSearching = false, failed = true))
    }
}
