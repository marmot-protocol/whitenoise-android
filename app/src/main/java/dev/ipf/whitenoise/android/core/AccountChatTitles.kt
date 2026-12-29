package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cachedUnnamedTitle
import java.util.concurrent.ConcurrentHashMap

/**
 * Chat titles as the list of [accountRef] shows them, also for a worker. They use that account's own nicknames, so a
 * switch while they are read cannot mix in another account's. Reading one requests nothing: the names still missing
 * are requested afterwards, while the account and [runtimeGeneration] are the current ones, and that request then
 * stays with them. A name known only from a notification counts as missing until the stored profile is read.
 */
internal class AccountChatTitles(
    private val appState: WhiteNoiseAppState,
    private val accountRef: String?,
    private val runtimeGeneration: Int,
    private val copy: GroupTitleCopy,
) {
    private val unsettledNames = ConcurrentHashMap.newKeySet<String>()

    /** The title of [item], from cached names only. */
    fun title(item: ChatListItem): String =
        chatListItemTitle(
            item = item,
            contactNickname = { appState.contactNicknameFor(accountRef, it) },
            memberTitle = { member ->
                val name = appState.contactDisplayNameCachedOrNull(accountRef, member)
                if (name == null || !appState.profiles.hasCachedPresentation(member)) unsettledNames += member
                name ?: appState.profiles.cachedUnnamedTitle(member)
            },
            copy = copy,
        )

    /**
     * Requests the names that are still missing, within the profile cooldown, unless another account or runtime is
     * current by now. For a name from a notification it only reads the stored profile, which may hold a newer one.
     * Called on the main thread, where accounts switch.
     */
    fun requestMissingNames() {
        if (appState.activeAccountRef != accountRef || appState.runtimeGeneration != runtimeGeneration) return
        val (named, unnamed) =
            unsettledNames.partition { appState.contactDisplayNameCachedOrNull(accountRef, it) != null }
        val unread = named.filterNot(appState.profiles::hasCachedPresentation)
        unsettledNames.removeAll(named.toSet() - unread.toSet())
        unread.forEach { appState.profiles.ensureProfileMaterialized(it) }
        appState.requestProfiles(unnamed)
    }
}
