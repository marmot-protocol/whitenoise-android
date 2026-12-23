package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/** The fields of a group the user changed and MDK has not confirmed yet. A null field was not changed. */
internal class PendingGroupEdit(
    val name: String? = null,
    val description: String? = null,
    val retentionSeconds: ULong? = null,
)

/**
 * Group changes on their way to MDK, drawn over the confirmed group so the user sees them at once (#5937). They are
 * display only: the group record keeps its confirmed values until MDK accepts the change, so sending, expiry and a
 * later edit never act on a value that may still fail. The app owns them, because the change outlives its screen.
 * Main thread only.
 */
internal class PendingGroupEdits {
    private val pending = mutableStateMapOf<String, PendingGroupEdit>()
    private val unsaved = mutableMapOf<String, GroupEditDraft>()

    /** What is on its way for this account's group, or null. Observable. */
    fun of(
        accountIdHex: String?,
        groupIdHex: String,
    ): PendingGroupEdit? = if (pending.isEmpty()) null else pending[key(accountIdHex, groupIdHex)]

    /** The title of this account's group while a new name is on its way, or null. An erased name reads as unnamed. */
    fun title(
        accountIdHex: String?,
        groupIdHex: String,
        copy: GroupTitleCopy,
    ): String? {
        val name = of(accountIdHex, groupIdHex)?.name ?: return null
        return ProfileSanitizer.displayName(name) ?: copy.unnamedGroupTitle
    }

    /** Shows [edit] until [end]. */
    fun begin(
        accountIdHex: String?,
        groupIdHex: String,
        edit: PendingGroupEdit,
    ) {
        pending[key(accountIdHex, groupIdHex)] = edit
    }

    /** Stops showing [edit], unless a newer one replaced it. */
    fun end(
        accountIdHex: String?,
        groupIdHex: String,
        edit: PendingGroupEdit,
    ) {
        val key = key(accountIdHex, groupIdHex)
        if (pending[key] === edit) pending.remove(key)
    }

    /** Keeps the text of an edit that was not saved, for the next time the editor opens. */
    fun keepUnsaved(
        accountIdHex: String?,
        groupIdHex: String,
        draft: GroupEditDraft,
    ) {
        unsaved[key(accountIdHex, groupIdHex)] = draft
    }

    /** Returns and forgets the text kept by [keepUnsaved]. */
    fun takeUnsaved(
        accountIdHex: String?,
        groupIdHex: String,
    ): GroupEditDraft? = unsaved.remove(key(accountIdHex, groupIdHex))

    /** Drops everything of an account that signed out or was wiped. */
    fun forget(accountIdHex: String) {
        val prefix = key(accountIdHex, "")
        pending.keys.filter { it.startsWith(prefix) }.forEach(pending::remove)
        unsaved.keys.removeAll { it.startsWith(prefix) }
    }

    /** One key per account and group, whatever the letter case of their ids. */
    private fun key(
        accountIdHex: String?,
        groupIdHex: String,
    ) = "${accountIdHex.orEmpty()}|$groupIdHex".lowercase()
}

/** What is on its way to MDK for this conversation's group, or null. */
internal val ConversationController.pendingGroupEdit: PendingGroupEdit?
    get() = appState.attachedChatList.pendingGroupEdits.of(conversationAccountIdHex, group.groupIdHex)

/** This group's title while a new name is on its way, or null. */
internal fun ConversationController.pendingTitle(copy: GroupTitleCopy): String? =
    appState.attachedChatList.pendingGroupEdits.title(conversationAccountIdHex, group.groupIdHex, copy)

/** The description to show: the one on its way to MDK, otherwise the confirmed one. */
internal val ConversationController.presentedDescription: String
    get() = pendingGroupEdit?.description ?: group.description

/** The disappearing-message timer to show. Only a label may use it, never expiry or sending. */
internal val ConversationController.presentedRetentionSeconds: ULong
    get() = pendingGroupEdit?.retentionSeconds ?: group.disappearingMessageSecs

/** Runs [change] while [edit] is shown over the confirmed group. */
internal suspend fun <T> ConversationController.whileShowing(
    edit: PendingGroupEdit,
    change: suspend () -> T,
): T {
    val edits = appState.attachedChatList.pendingGroupEdits
    val groupIdHex = group.groupIdHex
    edits.begin(conversationAccountIdHex, groupIdHex, edit)
    return try {
        change()
    } finally {
        edits.end(conversationAccountIdHex, groupIdHex, edit)
    }
}

/**
 * Saves [draft] in the background, so its editor can close at once. The new values are shown from now on. If the
 * save fails or the user declines it, the confirmed values return and the editor opens with the typed text again.
 */
internal fun ConversationController.saveGroupEdit(draft: GroupEditDraft) {
    val edits = appState.attachedChatList.pendingGroupEdits
    val groupIdHex = group.groupIdHex
    val name = draft.name.text.toString()
    val description = draft.description.text.toString()
    val edit =
        PendingGroupEdit(
            name = name.trim().takeIf { it != draft.openedName.trim() },
            description = description.trim().takeIf { it != draft.openedDescription.trim() },
        )
    clearLastMutationError()
    // Shown before the save starts, so the screen behind the closing editor never draws the old values.
    edits.begin(conversationAccountIdHex, groupIdHex, edit)
    appState.launchMutation {
        var saved = false
        try {
            saved =
                whileShowing(edit) {
                    this@saveGroupEdit.updateGroupProfile(name, description, draft.openedName, draft.openedDescription)
                }
        } finally {
            // Signing out dropped this account's texts already, and its late failure must not bring one back.
            val accountIsHere = appState.accounts.any { it.accountIdHex.equals(conversationAccountIdHex, true) }
            if (!saved && accountIsHere) edits.keepUnsaved(conversationAccountIdHex, groupIdHex, draft)
        }
    }
}
