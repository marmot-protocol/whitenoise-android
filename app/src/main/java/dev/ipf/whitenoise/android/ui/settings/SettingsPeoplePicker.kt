package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loadedChats
import dev.ipf.whitenoise.android.state.markedWith
import dev.ipf.whitenoise.android.state.peopleKnownFrom
import dev.ipf.whitenoise.android.state.picturesOfPeopleIn
import dev.ipf.whitenoise.android.ui.chats.newchat.deriveRecipientCandidates
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/**
 * Known people from [chats] in chat recency order, by default the loaded ones. Resolve private photos only for
 * the account that supplies these chats. Someone known only from chats that withhold their pictures shows initials
 * (#6279).
 */
@Composable
internal fun rememberSettingsPeople(
    appState: WhiteNoiseAppState,
    chats: List<ChatListItem> = appState.chatListItems,
): List<WhiteNoisePickerItem> {
    val owner = appState.activeAccountRef
    val activeHex = appState.activeAccount?.accountIdHex
    val revision = appState.profileRevisionForCompose
    val candidates =
        remember(appState, owner, activeHex, chats, revision) {
            deriveRecipientCandidates(chats, activeHex, appState::displayName, appState::npubForDisplay)
        }
    // Someone these chats withhold can still be in another loaded chat, an archived one for example.
    val known =
        remember(appState, owner, chats, appState.chatListItems, appState.archivedChatListItems) {
            appState.peopleKnownFrom(chats + appState.loadedChats(owner))
        }
    val followed = LocalFollowedPeople.current
    val pictures =
        remember(appState, owner, chats, followed) {
            appState.picturesOfPeopleIn(chats, isFollowed = followed::contains)
        }
    val people =
        remember(appState, candidates, known, followed, revision) {
            candidates.markedWith(known, appState, followed::contains)
        }
    val blocks = appState.runtimeMirrors.blocks
    return remember(appState, owner, people, revision, blocks.accountRef, blocks.revision, blocks.available) {
        people.map { person ->
            val hex = person.accountIdHex
            WhiteNoisePickerItem.person(
                id = hex.lowercase(Locale.ROOT),
                title = person.displayName,
                accountIdHex = hex,
                avatarUrl = appState.contactAvatarSource(hex, owner),
                allowRemoteAvatarFetch = person.mayRequestPicture && !blocks.isBlockedOrUnresolved(owner, hex),
                searchNpub = person.npub,
                pictures = pictures.takeIf { person.knownFromChats != null },
            )
        }
    }
}

/** A saved contact outside the loaded chats must stay searchable and removable. */
internal fun withSavedPeople(
    known: List<WhiteNoisePickerItem>,
    selected: Collection<String>,
    title: (String) -> String,
): List<WhiteNoisePickerItem> {
    val knownIds = known.mapTo(HashSet()) { it.id }
    return known + selected.filterNot(knownIds::contains).map { WhiteNoisePickerItem.person(it, title(it)) }
}
