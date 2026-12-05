package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.SearchUpdateTriggerFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserSearchSubscription
import dev.ipf.marmotkit.UserSearchUpdateFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.withLocalRecipientDisplayNames
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.marmotIoOwned
import dev.ipf.whitenoise.android.state.rethrowIfCancellation
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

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
        emit(
            RecipientUserSearchState(
                candidates = RecipientSearch.discoveredCandidates(aggregate.values.toList()),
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("FunctionNaming")
internal fun UserSearchStatusRow(
    @StringRes messageRes: Int,
    showProgress: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceMd),
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showProgress) {
            LoadingIndicator(modifier = Modifier.size(18.dp))
        }
        Text(
            stringResource(messageRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Runs one lifecycle-bound Marmot user search for a name or NIP-05 query.
 * Replacing the query or leaving the screen cancels the traversal and closes
 * its native subscription; no discovered people are persisted by Android.
 */
@Composable
internal fun rememberRecipientUserSearchState(
    query: String,
    appState: WhiteNoiseAppState,
    retryKey: Int = 0,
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
    // The follow list is read once per account snapshot, not per keystroke, and overlaps the debounce.
    val followScope = rememberCoroutineScope()
    val follows =
        remember(activeAccountRef, appState.runtimeGeneration, appState.relationshipRevision) {
            activeAccountRef?.let { ref ->
                RecipientSearchFollows(followScope) { appState.marmotIo { accountFollows(ref) } }
            }
        }
    val lastQuery = remember { arrayOf("") }
    val rawState =
        key(requestKey) {
            produceState(
                initialValue = RecipientUserSearchState(),
                key1 = requestKey,
            ) {
                val previousQuery = lastQuery[0]
                lastQuery[0] = trimmed
                if (trimmed.isEmpty() || !usesRecipientDirectorySearch(trimmed, appState::accountIdHexForMention)) {
                    value = RecipientUserSearchState()
                    return@produceState
                }
                if (activeAccountRef == null || activeAccountIdHex == null || follows == null) {
                    value = RecipientUserSearchState()
                    return@produceState
                }

                // Pending before the debounce elapses, not after — otherwise a query with
                // no local matches reads as a completed empty search while it waits.
                value = RecipientUserSearchState(isSearching = true)
                follows.prefetch()
                delay(recipientSearchDebounceMillis(previousQuery, trimmed))
                try {
                    val followedIds = awaitCurrentRecipientSearchValue { follows.await() }
                    value = value.copy(followedAccountIds = followedIds)
                    consumeRecipientSearch(appState, activeAccountIdHex, trimmed, followedIds) { value = it }
                    currentCoroutineContext().ensureActive()
                    if (value.isSearching) value = value.copy(isSearching = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    value = value.copy(isSearching = false, failed = true)
                }
            }
        }
    val presentationRevision = appState.profileRevisionForCompose
    return remember(rawState, activeAccountRef, presentationRevision) {
        derivedStateOf {
            rawState.value.copy(
                candidates =
                    withLocalRecipientDisplayNames(rawState.value.candidates) { accountIdHex ->
                        appState.contactNicknameFor(activeAccountRef, accountIdHex)
                    },
            )
        }
    }
}

/** Open and close one native search subscription while forwarding its ordered aggregate updates. */
private suspend fun consumeRecipientSearch(
    appState: WhiteNoiseAppState,
    activeAccountIdHex: String,
    query: String,
    followedIds: Set<String>,
    emit: (RecipientUserSearchState) -> Unit,
) {
    withClosedRecipientSearchSubscription(
        open = {
            // A cancellation as marmotIo returns would otherwise drop the opened search unclosed (#3718).
            appState.marmotIoOwned(UserSearchSubscription::close) {
                searchUsers(
                    accountIdHex = activeAccountIdHex,
                    query = query,
                    radiusStart = USER_SEARCH_RADIUS_START,
                    radiusEnd = USER_SEARCH_RADIUS_END,
                )
            }
        },
        consume = { activeSubscription ->
            aggregateRecipientSearchUpdates(
                nextUpdate = { appState.marmotIo { activeSubscription.nextUpdate() } },
                followedAccountIds = followedIds,
                emit = emit,
            )
        },
    )
}

private const val USER_SEARCH_RADIUS_START: UByte = 1u
private const val USER_SEARCH_RADIUS_END: UByte = 2u
