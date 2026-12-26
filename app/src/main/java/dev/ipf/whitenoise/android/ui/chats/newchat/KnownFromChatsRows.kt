package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loadedChats
import dev.ipf.whitenoise.android.state.markedWith
import dev.ipf.whitenoise.android.state.peopleKnownFrom
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople

/**
 * [people] with everyone marked whom the user knows only from their chats, so those chats decide about the picture
 * (#6279). Typing only marks again. The chats are read again when they change.
 */
@Composable
internal fun rememberKnownFromChats(
    appState: WhiteNoiseAppState,
    people: List<RecipientSearch.Candidate>,
): List<RecipientSearch.Candidate> {
    val known =
        remember(appState, appState.activeAccountRef, appState.chatListItems, appState.archivedChatListItems) {
            appState.peopleKnownFrom(appState.loadedChats(appState.activeAccountRef))
        }
    val followed = LocalFollowedPeople.current
    return remember(appState, people, known, followed, appState.profileRevisionForCompose) {
        people.markedWith(known, appState, followed::contains)
    }
}

/**
 * The fields a selection keeps of [person] when its screen is recreated: public references, a name to show until the
 * profile is read, and whether chats decide about the picture or a lookup did. Nothing a search found is kept.
 */
internal fun savedRecipient(person: RecipientSearch.Candidate): List<String> {
    val picture = person.knownFromChats?.toSaved() ?: LOOKED_UP.takeIf { person.isLookedUp }
    return listOf(person.accountIdHex, person.displayName, person.npub, picture.orEmpty())
}

/** The people [savedRecipient] kept in [saved]. An incomplete last person is dropped. */
internal fun restoredRecipients(saved: List<String>): List<RecipientSearch.Candidate> =
    saved.chunked(SAVED_RECIPIENT_FIELDS).filter { it.size == SAVED_RECIPIENT_FIELDS }.map { fields ->
        val (hex, name, npub) = fields
        val lookedUp = fields.last() == LOOKED_UP
        val mark = RecipientSearch.KnownFromChats.fromSaved(fields.last()).takeUnless { lookedUp }
        RecipientSearch.Candidate(hex, name, npub, isLookedUp = lookedUp, knownFromChats = mark)
    }

private const val SAVED_RECIPIENT_FIELDS = 4

/** Says that a saved person was looked up. No group ID looks like this. */
private const val LOOKED_UP = "looked-up"
