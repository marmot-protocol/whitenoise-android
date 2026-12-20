package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Static People you follow rows and states for screen and screenshot tests. */
internal object FriendsOnMarmotFixtures {
    private val names =
        listOf(
            "Ada Lovelace",
            "Bartholomew Montgomery-Fitzgerald of the Northern Relay Collective",
            "Chen Wei",
            "Dolores",
        )

    /** A cancel queue private to one test, so tests never share the app-wide one. */
    fun cleanup(scope: CoroutineScope) = FollowAvailabilityCleanup(scope, "test-account", mutableMapOf())

    /** A discovery on [scope] that summarizes inline, so Compose's idle wait covers its reads. */
    fun newDiscovery(
        reader: FollowAvailabilityReader,
        scope: CoroutineScope,
    ) = FriendsOnMarmotDiscovery(reader, scope, cleanup(scope), computeDispatcher = Dispatchers.Unconfined)

    fun hex(index: Int) = (index + 1).toString(16).padStart(64, 'b')

    fun people(count: Int): List<NewMessagePerson> =
        List(count) { index ->
            NewMessagePerson(
                candidate =
                    RecipientSearch.Candidate(
                        accountIdHex = hex(index),
                        displayName = names[index % names.size],
                        npub = "npub1${hex(index).take(58)}",
                        isFollowing = true,
                    ),
                subtitle = "npub1${hex(index).take(4)}…${hex(index).takeLast(4)}",
                avatarUrl = null,
            )
        }

    fun state(
        phase: FriendsOnMarmotPhase,
        total: Int,
        ready: Int,
        checked: Int = total,
        failed: Int = 0,
        unchecked: Int = 0,
        error: Boolean = false,
    ) = FriendsOnMarmotState(
        phase = phase,
        loaded = true,
        total = total,
        checked = checked,
        failed = failed,
        unchecked = unchecked,
        readyIds = List(ready, ::hex),
        error =
            if (error) {
                ErrorPresentation(AppText.Resource(R.string.friends_on_marmot_error), "report", retryable = true)
            } else {
                null
            },
    )

    fun actions(
        chat: (RecipientSearch.Candidate) -> Unit = {},
        profile: (RecipientSearch.Candidate) -> Unit = {},
        retry: () -> Unit = {},
        invite: () -> Unit = {},
        back: () -> Unit = {},
    ) = FriendsOnMarmotActions(
        back = back,
        chat = { candidate, _ -> chat(candidate) },
        profile = { candidate, _ -> profile(candidate) },
        invite = invite,
        retry = retry,
        retryChat = {},
        copyError = {},
    )
}
