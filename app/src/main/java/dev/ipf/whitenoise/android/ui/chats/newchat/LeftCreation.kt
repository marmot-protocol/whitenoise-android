package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.groupCreateSelectionFailureDetail
import dev.ipf.whitenoise.android.state.isAmbiguousRelayDeliveryError
import dev.ipf.whitenoise.android.state.presentFailure
import java.util.WeakHashMap

/** What makes two group creations the same one: the creating account, the name and the people. */
internal data class GroupCreationIdentity(
    val account: String,
    val name: String,
    val members: Set<String>,
)

/**
 * The group creations still running, kept outside the setup screen: leaving the screen does not stop a creation, so
 * opening New group again must not start the same group a second time. Used on the main thread only.
 */
internal object RunningGroupCreations {
    private val running = WeakHashMap<WhiteNoiseAppState, MutableSet<GroupCreationIdentity>>()

    /** Records [submission] as running, or returns null while the same group is still being created. */
    fun begin(
        appState: WhiteNoiseAppState,
        account: String,
        submission: NewGroupSubmission,
        reopensCreated: Boolean,
    ): GroupCreationIdentity? {
        val members = submission.members.mapTo(mutableSetOf(), ::canonicalMemberHex)
        val identity = GroupCreationIdentity(account, submission.name, members)
        val started = running.getOrPut(appState) { mutableSetOf() }.add(identity)
        return identity.takeIf { started || reopensCreated }
    }

    /** Forgets [creation] once it created its group or failed. */
    fun end(
        appState: WhiteNoiseAppState,
        creation: GroupCreationIdentity,
    ) {
        running[appState]?.remove(creation)
    }
}

/**
 * Why a group was not created, naming the affected person when MDK reported one. A relay that never answered leaves
 * the outcome unknown, so the text sends the user to the chat list instead of asking for another try.
 */
internal fun groupCreationFailureDetail(
    appState: WhiteNoiseAppState,
    failure: Throwable,
    submitted: List<RecipientSearch.Candidate>,
    recipient: RecipientSearch.Candidate?,
): AppText =
    if (isAmbiguousRelayDeliveryError(failure)) {
        AppText.Resource(R.string.chat_create_outcome_unknown)
    } else {
        groupCreateSelectionFailureDetail(failure, recipient?.displayName) { ref ->
            submitted
                .firstOrNull { it.accountIdHex.equals(ref, ignoreCase = true) }
                ?.let { selectedMemberDisplayName(it, appState) }
                .orEmpty()
        }
    }

/** Says once which chat could not be created, for a user who left before its creation ended. */
internal fun WhiteNoiseAppState.presentLeftCreationFailure(
    chatName: String,
    failure: Throwable,
    detail: AppText,
) = presentFailure(leftCreationTitle(chatName, detail), "LEFT_CHAT_CREATE", failure, detail)

/**
 * Hands why a direct chat could not be started to its page through [show] while the user is still [onPage], and
 * otherwise says once which chat it was. A chat that exists and only could not be read yet needs no notice, since the
 * chat list shows it.
 */
internal fun WhiteNoiseAppState.deliverChatFailure(
    error: StartChatErrorUiState,
    onPage: Boolean,
    show: (StartChatErrorUiState) -> Unit,
) {
    if (onPage) return show(error)
    if (error.retryGroupIdHex != null) return
    val name = error.recipientName?.takeIf(String::isNotBlank) ?: displayName(error.progressHex)
    presentText(leftCreationTitle(name, error.detail), error.detail, error.copyable, error.diagnosticReport)
}

/** Names the chat a notice is about, since its screen is gone, and calls it failed only when [detail] is sure of it. */
private fun leftCreationTitle(
    name: String,
    detail: AppText,
): AppText {
    val unknown = detail == AppText.Resource(R.string.chat_create_outcome_unknown)
    val failed = R.string.chat_create_failed_after_leaving
    return AppText.Resource(if (unknown) R.string.chat_create_unconfirmed_after_leaving else failed, listOf(name))
}
