package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.activeAccountInvite
import dev.ipf.whitenoise.android.share.shareAppInvite
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.folderNeedsCompleteChatList
import dev.ipf.whitenoise.android.state.heldRowsPartial
import dev.ipf.whitenoise.android.state.isJoiningChats
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.common.StateAction
import dev.ipf.whitenoise.android.ui.common.StatePage
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.devices.linkChatProgressText
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Whether the selected [folderId] shows loading rather than "no chats": it asked the list for every chat, which
 * the rows [controller] holds may still be missing (#6387). Unread-only and search answer from their own reads
 * ([ownRead]). The check matches the shell's own request, so a folder that did not ask never waits on it.
 */
internal fun loadedRowFolderPending(
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    folderId: String?,
    ownRead: Boolean,
): Boolean {
    if (folderId == null || ownRead || !controller.heldRowsPartial()) return false
    val account = appState.activeAccountRef ?: return false
    val facts = appState.smartFolderAccountFacts(account)
    return appState.chatFolderPreferences.folderNeedsCompleteChatList(account, folderId, facts)
}

/** Empty filtering remains specific to query, unread folder, or the selected folder's contents. */
@Composable
internal fun ChatListNoResults(
    query: String,
    unreadFolderSelected: Boolean,
    filtersActive: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
) {
    val searching = query.isNotEmpty() || filtersActive
    val title =
        when {
            searching -> stringResource(R.string.no_results)
            unreadFolderSelected -> stringResource(R.string.chat_rows_no_unread_title)
            else -> stringResource(R.string.chat_rows_no_chats_title)
        }
    val detail =
        when {
            searching -> stringResource(R.string.chat_rows_no_results_detail)
            unreadFolderSelected -> stringResource(R.string.chat_rows_no_unread_detail)
            else -> stringResource(R.string.chat_rows_empty_folder_detail)
        }
    StatePage(title = title, message = detail, scrollState = scrollState)
}

/** Only the ordinary empty Chats view offers first-run actions. */
internal fun ChatsController.showsFirstRun(
    listEmpty: Boolean,
    otherScope: Boolean,
): Boolean = listEmpty && !otherScope && !isLoading && error == null && archivedItems.isEmpty()

/** The empty chat list for the profile in view, which says so when its chats are still arriving after linking. */
@Composable
internal fun EmptyChats(
    appState: WhiteNoiseAppState,
    onCreate: () -> Unit,
    onWelcome: ((WelcomeAction) -> Unit)? = null,
    canShareInvite: () -> Boolean = { true },
    scrollState: ScrollState = rememberScrollState(),
    onLaunch: (NewMessageFlowLaunch) -> Unit = {},
) {
    val links = appState.deviceLinkRequests
    val snapshot = appState.activeAccountRef?.let { links.snapshots[it] }
    val progress = snapshot?.chatProgress?.firstOrNull { it.onNewDevice && it.isJoiningChats() }
    val awaiting = rememberAwaitingChatCount(appState.activeAccountRef?.let { links.linkedAwaitingCount[it] })
    val arriving = progress != null || awaiting
    if (onWelcome != null && !arriving) {
        val search = { origin: Rect? ->
            launchWelcomeSearch(origin, onLaunch, onCreate)
        }
        WelcomeChatsWithInvite(appState, onWelcome, search, canShareInvite, scrollState)
    } else {
        EmptyChats(
            onCreate,
            progress = progress,
            arriving = arriving,
            scrollState = scrollState,
            onCreateOrigin = { onLaunch(NewMessageFlowLaunch(it)) },
        )
    }
}

/**
 * Names the profile in view and keeps its invite chooser scoped to that account and an uncovered Chats surface.
 */
@Composable
private fun WelcomeChatsWithInvite(
    appState: WhiteNoiseAppState,
    onWelcome: (WelcomeAction) -> Unit,
    onSearch: (Rect?) -> Unit,
    canShareInvite: () -> Boolean,
    scrollState: ScrollState,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val invite = activeAccountInvite(appState)
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    val currentCanShareInvite by rememberUpdatedState(canShareInvite)
    var shareJob by remember(accountRef, runtimeGeneration) { mutableStateOf<Job?>(null) }

    /** True while the same account, runtime and share permission that composed this welcome still apply. */
    fun isCurrent(): Boolean = welcomeIsCurrent(appState, accountRef, runtimeGeneration) && currentCanShareInvite()

    LaunchedEffect(canShareInvite()) {
        if (!currentCanShareInvite()) shareJob?.cancel()
    }

    /** Runs a welcome action; Invite shares at most once at a time and only while the welcome is current. */
    fun run(
        action: WelcomeAction,
        origin: Rect?,
    ) {
        if (action != WelcomeAction.Invite) shareJob?.cancel()
        when {
            action == WelcomeAction.Search -> onSearch(origin)
            action != WelcomeAction.Invite -> onWelcome(action)
            shareJob?.isActive != true && isCurrent() ->
                shareJob =
                    scope.launch {
                        appState.shareAppInvite(context, invite, "EMPTY_CHATS_INVITE_SHARE", ::isCurrent)
                    }
        }
    }

    val created = accountRef != null && appState.firstRunChats.createdAccount == accountRef
    WelcomeChats(
        name = welcomeName(appState, created),
        scrollState = scrollState,
        created = created,
        onAction = ::run,
    )
}

/** True while [accountRef] is still the active, unlocked account of [runtimeGeneration] and is not being removed. */
private fun welcomeIsCurrent(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    runtimeGeneration: Int,
): Boolean =
    accountRef != null &&
        appState.activeAccountRef == accountRef &&
        appState.runtimeGeneration == runtimeGeneration &&
        !appState.appLock.screenVisible &&
        !appState.signOutInProgress &&
        !appState.wipeInProgress

/** Runs the tap that created the account once its Chats is visible, even if a conversation has arrived. */
@Composable
internal fun FirstRunTapEffect(
    appState: WhiteNoiseAppState,
    onWelcome: ((WelcomeAction) -> Unit)?,
    canReplay: () -> Boolean,
    onCreate: () -> Unit,
    onLaunch: (NewMessageFlowLaunch) -> Unit,
) {
    if (onWelcome == null) return
    val accountRef = appState.activeAccountRef
    val runtimeGeneration = appState.runtimeGeneration
    val firstRun = appState.firstRunChats

    fun ready(): Boolean =
        accountRef == firstRun.createdAccount &&
            (firstRun.pendingAction != null || firstRun.pendingProfile != null) &&
            welcomeIsCurrent(appState, accountRef, runtimeGeneration) &&
            canReplay()
    LaunchedEffect(appState, accountRef, runtimeGeneration, ready()) {
        if (ready()) {
            firstRun.takePendingProfile()?.let(appState::presentNostrProfile)
            val name = firstRun.takePendingAction()
            when (val action = WelcomeAction.entries.firstOrNull { it.name == name }) {
                WelcomeAction.Search -> launchWelcomeSearch(null, onLaunch, onCreate)
                WelcomeAction.CreateGroup -> {
                    onLaunch(NewMessageFlowLaunch(origin = null, startInGroup = true))
                    onCreate()
                }
                null -> Unit
                else -> onWelcome(action)
            }
        }
    }
}

private fun launchWelcomeSearch(
    origin: Rect?,
    onLaunch: (NewMessageFlowLaunch) -> Unit,
    onCreate: () -> Unit,
) {
    onLaunch(NewMessageFlowLaunch(origin, focusSearch = true))
    onCreate()
}

/** The profile name others see; before the created account's profile is cached, the name setup published. */
private fun welcomeName(
    appState: WhiteNoiseAppState,
    created: Boolean,
): String? {
    val id = appState.activeAccount?.accountIdHex ?: return null
    return appState.contactDisplayNameCachedOrNull(id)
        ?: appState.firstRunChats.createdName.takeIf { created }
        ?: appState.accountDisplayNameCached(id)
}

/**
 * Keeps the existing actionable first-chat entry while adopting the prototype's title/detail presentation. While
 * [arriving], a newly linked device says its chats are on their way instead of claiming there are none, with
 * MDK's [progress] count once it has one.
 */
@Composable
internal fun EmptyChats(
    onCreate: () -> Unit,
    progress: LinkChatProgressFfi? = null,
    arriving: Boolean = progress != null,
    scrollState: ScrollState = rememberScrollState(),
    onCreateOrigin: (Rect?) -> Unit = {},
) {
    val title = if (arriving) R.string.chats_arriving_title else R.string.chat_rows_no_chats_title
    val detail = if (arriving) R.string.chats_arriving_detail else R.string.chat_rows_no_chats_detail
    val (origin, create) =
        rememberMeasuredControlClick {
            onCreateOrigin(it)
            onCreate()
        }
    StatePage(
        title = stringResource(title),
        message = stringResource(detail),
        scrollState = scrollState,
        extra = {
            if (progress != null) {
                val left = minOf(progress.remaining, progress.total)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = linkChatProgressText(progress),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (progress.total > 0u) {
                        val done = (progress.total - left).toFloat() / progress.total.toFloat()
                        LinearProgressIndicator(progress = { done }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            } else if (arriving) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        },
        primary = StateAction(stringResource(R.string.new_chat), create, modifier = origin),
    )
}

/** Archived scope uses its own native empty condition; it does not claim that every conversation is absent. */
@Composable
internal fun EmptyArchivedChats(scrollState: ScrollState = rememberScrollState()) {
    StatePage(
        title = stringResource(R.string.chat_rows_no_archived_title),
        message = stringResource(R.string.chat_rows_no_archived_detail),
        scrollState = scrollState,
    )
}
