package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.AccountWideRead
import dev.ipf.whitenoise.android.state.ProfileAccountWideGroups
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.groupsInvitingProfile
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.state.readAccountWideForwardTargets
import dev.ipf.whitenoise.android.state.requestProfileGroupMembers
import dev.ipf.whitenoise.android.ui.chats.newchat.rememberOffWindowRecipientRevision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The chats beyond the retained chat-list window behind one open profile surface (#2983). It reads MDK's
 * account-wide snapshot, sends roster requests for chats outside the window through that snapshot, and records
 * which of those rosters stayed unresolved, so a picker offers Retry instead of loading forever.
 *
 * A snapshot is served only while the controller's chat rows are at the [rowsRevision] it was read under: a
 * chat deleted from this device since then would still be in it, and the window no longer holds its row to
 * shadow it.
 */
@Stable
internal class ProfileAccountWideGroupsHolder(
    private val appState: WhiteNoiseAppState,
    private val scope: CoroutineScope,
    private val rowsRevision: () -> Long = { appState.chatRowsRevision() },
) {
    private val accountAtOpen = appState.activeAccountRef
    private val runtimeAtOpen = appState.runtimeGeneration

    /** Requires the holder's opening account and runtime before exposing snapshots or starting another read. */
    private fun ownsCurrentAccount(): Boolean {
        val sameRuntime = appState.runtimeGeneration == runtimeAtOpen
        return sameRuntime && appState.activeAccountRef == accountAtOpen
    }

    /** The latest snapshot and failures, replaced rather than mutated so Compose observes every change. */
    var value by mutableStateOf(ProfileAccountWideGroups())
        private set

    /** The chat-row revision [value]'s snapshot was read under, or null before the first read. */
    private var loadedRevision by mutableStateOf<Long?>(null)

    /** Identifies the newest read, so a slower older read can never replace its result. */
    private var latestRead = 0L

    /** The lookups to serve now: the latest snapshot if it matches the current chat rows, else none. */
    fun current(): ProfileAccountWideGroups =
        if (ownsCurrentAccount() && loadedRevision == rowsRevision()) {
            value
        } else {
            ProfileAccountWideGroups()
        }

    /**
     * Reads the account-wide snapshot. The result applies only if this is still the newest read and the chat
     * rows have not changed since it started. A failed read is recorded so the lookups offer Retry, while a
     * read that could not run leaves them on the retained rows alone.
     */
    suspend fun load() {
        if (!ownsCurrentAccount()) return
        val token = ++latestRead
        val revision = rowsRevision()
        val read = appState.readAccountWideForwardTargets()
        if (ownsCurrentAccount() && token == latestRead && revision == rowsRevision()) {
            value =
                ProfileAccountWideGroups(
                    snapshot = (read as? AccountWideRead.Loaded)?.snapshot,
                    readFailed = read is AccountWideRead.Failed,
                )
            loadedRevision = revision
        }
    }

    /** Re-read native account-wide rows after a committed membership change, even for a resolved roster. */
    suspend fun refreshAfterMembershipChange() {
        if (!ownsCurrentAccount()) return
        loadedRevision = null
        load()
    }

    /**
     * Requests the rosters of [groupIds]: retained chats through the controller as before, chats beyond the
     * window through the snapshot. [retry] clears their earlier failures first, and rereads a snapshot whose
     * first read failed.
     */
    fun requestMembers(
        groupIds: Set<String>,
        retry: Boolean = false,
    ) {
        if (!ownsCurrentAccount()) return
        appState.requestProfileGroupMembers(groupIds, retry)
        recordUnresolved(groupIds, retry) { it.resolveMembersBeyondWindow(groupIds) }
    }

    /**
     * Reads the rosters of [groupIds] from local storage, chats inside the window included, and requests
     * nobody's profile. Every roster that could not be read is recorded as failed. [retry] works as in
     * [requestMembers].
     */
    fun readMembersLocally(
        groupIds: Set<String>,
        retry: Boolean = false,
    ) {
        if (!ownsCurrentAccount()) return
        recordUnresolved(groupIds, retry) { it.readMembersLocally(groupIds) }
    }

    /** Runs [resolve] on the current snapshot and records the groups it returns as failed. */
    private fun recordUnresolved(
        groupIds: Set<String>,
        retry: Boolean,
        resolve: suspend (AccountWideForwardTargets) -> Set<String>,
    ) {
        val snapshot = value.snapshot
        if (snapshot == null) {
            if (retry) scope.launch { load() }
            return
        }
        if (retry) value = value.copy(failedGroupIds = value.failedGroupIds - groupIds)
        scope.launch {
            val missing = resolve(snapshot)
            if (value.snapshot === snapshot) {
                value = value.copy(failedGroupIds = value.failedGroupIds - groupIds + missing)
            }
        }
    }
}

/**
 * Keeps one [ProfileAccountWideGroupsHolder] per active account and, once [enabled], reads its snapshot again
 * whenever the controller's chat rows change or the caller's [refreshRevision] advances. A surface that is not showing
 * group lookups never pays for the account-wide read.
 */
@Composable
internal fun rememberProfileAccountWideGroups(
    appState: WhiteNoiseAppState,
    enabled: Boolean,
    refreshRevision: Long = 0L,
): ProfileAccountWideGroupsHolder {
    val scope = rememberCoroutineScope()
    val accountRef = appState.activeAccountRef
    val holder =
        remember(appState, accountRef, appState.runtimeGeneration) { ProfileAccountWideGroupsHolder(appState, scope) }
    val rowsRevision = appState.chatRowsRevision()
    LaunchedEffect(holder, enabled, rowsRevision, refreshRevision) {
        if (enabled) holder.load()
    }
    return holder
}

/** The complete chat list one part of a screen reads, for the other parts that need it. Null where none is shared. */
internal val LocalAccountWideChats = compositionLocalOf<ProfileAccountWideGroupsHolder?> { null }

/**
 * The complete list of [accountRef]'s chats: the one the screen shares, or one read here. It is read only while that
 * account is active, and again when a chat outside the loaded rows changes.
 */
@Composable
internal fun rememberAccountWideChats(
    appState: WhiteNoiseAppState,
    accountRef: String?,
): ProfileAccountWideGroupsHolder {
    LocalAccountWideChats.current?.let { return it }
    val leaving = appState.signOutInProgress || appState.wipeInProgress
    val readable =
        appState.groupPresentationChatsController?.takeIf {
            !leaving && accountRef == appState.activeAccountRef && it.boundAccountRef == accountRef
        }
    val offWindow = rememberOffWindowRecipientRevision(readable)
    return rememberProfileAccountWideGroups(appState, enabled = readable != null, refreshRevision = offWindow)
}

/** Projects one profile group picker's state for a target identity from the live controller caches. */
internal typealias ProfileGroupPickerProjection =
    WhiteNoiseAppState.(String, ProfileAccountWideGroups) -> ProfileGroupPickerState

/**
 * Remembers one profile group picker's state for [targetAccountIdHex] through [project]. It recomputes on
 * [WhiteNoiseAppState.forwardTargetsRevision] and the roster revision rather than on the visible chat-list
 * items, because those stay frozen while the chat list is hidden behind a conversation, and group changes
 * there must still reach a picker opened from a profile or a direct chat's settings. It also recomputes when a
 * local invite for the target starts or settles, which changes neither revision. An invite for someone else only
 * recomposes the caller.
 */
@Composable
internal fun rememberProfileGroupPickerState(
    appState: WhiteNoiseAppState,
    targetAccountIdHex: String?,
    accountWide: ProfileAccountWideGroups,
    project: ProfileGroupPickerProjection,
): ProfileGroupPickerState {
    val liveGroupsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    // Read only to recompose when the operation changes; the groups it still invites this target to are the key.
    appState.profileGroupInvites.state
        .collectAsState()
        .value
    val inviting = targetAccountIdHex?.let(appState::groupsInvitingProfile).orEmpty()
    return remember(targetAccountIdHex, liveGroupsRevision, rosterRevision, inviting, accountWide) {
        targetAccountIdHex?.let { appState.project(it, accountWide) } ?: ProfileGroupPickerState.empty()
    }
}

/** The controller's chat-row membership revision, or 0 before a controller is attached. */
private fun WhiteNoiseAppState.chatRowsRevision(): Long {
    val controller = groupPresentationChatsController ?: return 0L
    return controller.materializedGroupsRevision
}
