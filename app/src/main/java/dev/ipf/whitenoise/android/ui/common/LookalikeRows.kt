package dev.ipf.whitenoise.android.ui.common

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarCacheChanges
import dev.ipf.whitenoise.android.core.ImpersonationDetector
import dev.ipf.whitenoise.android.core.LookalikeCandidate
import dev.ipf.whitenoise.android.core.LookalikeMatch
import dev.ipf.whitenoise.android.core.LookalikeSeverity
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.MAX_STORED_PROFILES
import dev.ipf.whitenoise.android.state.TrustedContactIndex
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.collectTrustedContactIndex
import dev.ipf.whitenoise.android.state.dismissLookalikeWarning
import dev.ipf.whitenoise.android.state.lookalikeDismissalPreferences
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.readStoredProfiles
import dev.ipf.whitenoise.android.state.withCachedLookalikeProfile
import dev.ipf.whitenoise.android.ui.profile.LocalAccountWideChats
import dev.ipf.whitenoise.android.ui.profile.ProfileAccountWideGroupsHolder
import dev.ipf.whitenoise.android.ui.profile.rememberAccountWideChats
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext

private class LookalikeIndex(
    val appState: WhiteNoiseAppState,
    val accountRef: String,
    val trusted: TrustedContactIndex,
    val followedAccountIds: Set<String>,
    val dismissed: Set<Pair<String, String>>,
    val ready: Boolean,
)

private const val PICTURE_CACHE_SETTLE_MS = 150L

private val LocalLookalikeIndex = compositionLocalOf<LookalikeIndex?> { null }

/**
 * Share one account-scoped, off-main snapshot across the visible rows of a picker or roster. A screen that already
 * reads the account's complete chat list outside [content] passes its [accountWide]; [content] finds the list in
 * [LocalAccountWideChats] either way, so one screen reads it once.
 */
@Composable
internal fun ProvideLookalikeRows(
    appState: WhiteNoiseAppState,
    accountRef: String? = appState.activeAccountRef,
    accountWide: ProfileAccountWideGroupsHolder? = null,
    content: @Composable () -> Unit,
) {
    val chats = accountWide ?: rememberAccountWideChats(appState, accountRef)
    val index = rememberLookalikeIndex(appState, accountRef, Dispatchers.Default, chats)
    CompositionLocalProvider(
        LocalLookalikeIndex provides index,
        LocalAccountWideChats provides chats,
        content = content,
    )
}

/** Keep the last snapshot for display while new references load. Only the current revision can enable Dismiss. */
@OptIn(FlowPreview::class)
@Composable
private fun rememberLookalikeIndex(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    dispatcher: CoroutineDispatcher,
    accountWide: ProfileAccountWideGroupsHolder? = null,
): LookalikeIndex? {
    // A notification may open another account's invite. Never borrow the active account's follows.
    val active = appState.activeAccountRef
    val follows =
        when {
            accountRef == null -> null
            accountRef == active -> LocalFollowedPeople.current.idsForAccount(accountRef)
            else -> emptySet()
        }
    val unavailable = appState.wipeInProgress || appState.signOutInProgress
    if (accountRef == null || follows == null || unavailable) return null
    val accounts = appState.accounts
    val own = remember(accounts) { accounts.mapTo(hashSetOf()) { it.accountIdHex.lowercase() } }
    val orderedPeers = rememberDirectChatPeers(appState, accountRef, own, accountWide)
    val storedPeers = remember(orderedPeers) { orderedPeers.take(MAX_STORED_PROFILES) }
    val peers = remember(orderedPeers) { orderedPeers.toSet() }
    val dismissals = appState.lookalikeDismissalPreferences
    val snapshot by dismissals.state.collectAsState()
    val marks by appState.myAgentsStore.revision.collectAsState()
    val dismissed = remember(accountRef, snapshot) { dismissals.dismissedPairs(accountRef, snapshot) }
    val initialPictureRevision = remember { AvatarCacheChanges.publicPictureRevision.value }
    val pictureChanges = remember { AvatarCacheChanges.publicPictureRevision.debounce(PICTURE_CACHE_SETTLE_MS) }
    val pictures by pictureChanges.collectAsState(initialPictureRevision)
    return key(appState, accountRef, active, appState.runtimeGeneration, own) {
        LaunchedEffect(storedPeers, appState.profiles.revisions.epoch) {
            appState.profiles.readStoredProfiles(storedPeers)
        }
        val profiles = appState.profileRevisionForCompose
        val revision = remember(follows, peers, marks, profiles, pictures, dispatcher) { Any() }
        val built by produceState<Pair<Any, TrustedContactIndex>?>(null, revision) {
            value =
                withContext(dispatcher) {
                    revision to appState.collectTrustedContactIndex(accountRef, follows, peers, own)
                }
        }
        val completed = built
        remember(completed, dismissed, revision) {
            completed?.let { (source, trusted) ->
                LookalikeIndex(appState, accountRef, trusted, follows, dismissed, ready = source === revision)
            }
        }
    }
}

/** Bind the action target and match together, even during a refresh of the same sheet. */
private data class LookalikeResult(
    val request: LookalikeMatchRequest,
    val match: LookalikeMatch?,
    val brand: Boolean,
    val index: LookalikeIndex,
)

/** Keep the banner in place during a refresh without offering an obsolete action. */
internal class LookalikeNotice(
    private val request: LookalikeMatchRequest,
    val match: LookalikeMatch,
    val dismissEnabled: Boolean,
) {
    /** Persist only the visible caution for this account and contact pair. */
    fun dismiss() {
        if (dismissEnabled && match.severity == LookalikeSeverity.Caution) {
            request.appState.dismissLookalikeWarning(
                request.accountRef,
                request.candidateHex,
                match.matchedAccountIdHex,
            )
        }
    }
}

/**
 * Profile and invite surfaces already handle official identities and brand claims separately. A surface that already
 * reads the account's complete chat list passes its [accountWide], so the list is not read twice.
 */
@Composable
internal fun rememberLookalikeMatch(
    request: LookalikeMatchRequest,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    accountWide: ProfileAccountWideGroupsHolder? = null,
): LookalikeNotice? {
    val index = rememberLookalikeIndex(request.appState, request.accountRef, dispatcher, accountWide) ?: return null
    val result = rememberLookalikeResult(request, index, dispatcher, checkBrand = false)
    return result?.match?.let { LookalikeNotice(request, it, dismissEnabled = result.index === index) }
}

/** Discard a previous candidate immediately, even when its replacement is still being compared. */
@Composable
private fun rememberLookalikeResult(
    request: LookalikeMatchRequest,
    index: LookalikeIndex,
    dispatcher: CoroutineDispatcher,
    checkBrand: Boolean,
): LookalikeResult? {
    val hex = request.candidateHex?.trim()?.lowercase()
    if (hex.isNullOrEmpty() || hex in index.followedAccountIds || hex in index.trusted.accountIds) return null
    val result by produceState<LookalikeResult?>(null, request, index, dispatcher, checkBrand) {
        if (!index.ready) return@produceState
        value =
            withContext(dispatcher) {
                val candidate =
                    request.appState.withCachedLookalikeProfile(
                        LookalikeCandidate(hex, request.candidateLabels, request.candidateNip05),
                        request.candidatePictureUrl,
                        request.selectedTitle,
                        request.selectedRecipient,
                        request.selectedPublishedProfile,
                    )
                val brand = checkBrand && candidate.claimsBrand()
                val match =
                    if (brand) {
                        null
                    } else {
                        ImpersonationDetector.detectCanonical(
                            candidate,
                            index.trusted.references,
                            index.trusted.accountIds,
                            index.dismissed,
                        )
                    }
                LookalikeResult(request, match, brand, index)
            }
    }
    // Keep an unchanged request visible while its references refresh. A different request has no valid Dismiss.
    return result?.takeIf { it.request == request }?.takeUnless {
        val match = it.match
        match?.severity == LookalikeSeverity.Caution && (hex to match.matchedAccountIdHex) in index.dismissed
    }
}

/** Check each public label because the handle can claim a brand even when the display name looks ordinary. */
private fun LookalikeCandidate.claimsBrand(): Boolean =
    if (labels.isEmpty()) {
        OfficialAccounts.isSuspectedBrandImpersonator(accountIdHex, null, nip05)
    } else {
        labels.any { OfficialAccounts.isSuspectedBrandImpersonator(accountIdHex, it, nip05) }
    }

/** Add a compact, non-interactive line. The full explanation and dismissal stay on the profile. */
@Composable
internal fun lookalikeSecondaryContent(
    candidate: LookalikeCandidate?,
    existing: (@Composable () -> Unit)?,
    candidatePictureUrl: String? = null,
    selectedTitle: String? = null,
    selectedRecipient: RecipientSearch.Candidate? = null,
    selectedPublishedProfile: UserProfileMetadataFfi? = null,
): (@Composable () -> Unit)? {
    val index = LocalLookalikeIndex.current
    val result =
        if (index != null && candidate != null) {
            val request =
                LookalikeMatchRequest(
                    index.appState,
                    index.accountRef,
                    candidate.accountIdHex,
                    candidate.labels,
                    candidate.nip05,
                    candidatePictureUrl,
                    selectedTitle,
                    selectedRecipient,
                    selectedPublishedProfile,
                )
            rememberLookalikeResult(request, index, Dispatchers.Default, checkBrand = true)
        } else {
            null
        }
    if (result == null || (!result.brand && result.match == null)) return existing
    val high = result.brand || result.match?.severity == LookalikeSeverity.High
    val label = result.match?.lookalikeTitle() ?: R.string.brand_impersonation_warning_title
    return {
        existing?.invoke()
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelMedium,
            color = if (high) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
