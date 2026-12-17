package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.newchat.deriveRecipientCandidates
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/** Keep the editor’s people list, search context and account-bound key resolver together. */
internal class FolderPeople(
    val rows: List<WhiteNoisePickerItem>,
    val appState: WhiteNoiseAppState? = null,
    val resolveKey: suspend (String) -> String?,
)

/** Known people in chat recency order. Resolve private photos only for the account that supplies these chats. */
@Composable
internal fun rememberSettingsPeople(appState: WhiteNoiseAppState): List<WhiteNoisePickerItem> {
    val owner = appState.activeAccountRef
    val activeHex = appState.activeAccount?.accountIdHex
    val revision = appState.profileRevisionForCompose
    val candidates =
        remember(appState, owner, activeHex, appState.chatListItems, revision) {
            deriveRecipientCandidates(appState, activeHex)
        }
    val blocks = appState.runtimeMirrors.blocks
    return remember(appState, owner, candidates, revision, blocks.accountRef, blocks.revision, blocks.available) {
        candidates.map { person ->
            val hex = person.accountIdHex
            WhiteNoisePickerItem.person(
                id = hex.lowercase(Locale.ROOT),
                title = person.displayName,
                accountIdHex = hex,
                avatarUrl = appState.contactAvatarSource(hex, owner),
                allowRemoteAvatarFetch = !blocks.isBlockedOrUnresolved(owner, hex),
                searchNpub = person.npub,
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
