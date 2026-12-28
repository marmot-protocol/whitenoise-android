package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/** The fields of a group the user changed and MDK has not confirmed yet. A null field was not changed. */
internal class PendingGroupEdit(
    val name: String? = null,
    val description: String? = null,
    val retentionSeconds: ULong? = null,
)

/** A group name MDK accepted, with the titles it took the place of. */
internal class SavedGroupName(
    val name: String,
    val replaced: Set<String>,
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

    /** Names MDK accepted while an open conversation can still show a window frame from before. */
    private val saved = mutableStateMapOf<String, SavedGroupName>()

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

    /** Remembers that [name] took the place of the [replaced] titles, for windows that still show one of them. */
    fun recordSaved(
        accountIdHex: String?,
        groupIdHex: String,
        name: String,
        replaced: Set<String>,
    ) {
        val key = key(accountIdHex, groupIdHex)
        val earlier = saved[key]
        saved[key] = SavedGroupName(name, replaced + earlier?.replaced.orEmpty() + setOfNotNull(earlier?.name) - name)
    }

    /** The saved name that open windows of this group may not show yet, or null. */
    fun savedName(
        accountIdHex: String?,
        groupIdHex: String,
    ): SavedGroupName? = saved[key(accountIdHex, groupIdHex)]

    /** Forgets [name] once a window has caught up with it, unless a newer one was saved since. */
    fun endSaved(
        accountIdHex: String?,
        groupIdHex: String,
        name: SavedGroupName,
    ) {
        val key = key(accountIdHex, groupIdHex)
        if (saved[key] === name) saved.remove(key)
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
        saved.keys.filter { it.startsWith(prefix) }.forEach(saved::remove)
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

/** This conversation's saved name that its window may not show yet, or null. */
internal val ConversationController.savedGroupName: SavedGroupName?
    get() = appState.attachedChatList.pendingGroupEdits.savedName(conversationAccountIdHex, group.groupIdHex)

/**
 * Whether the installed window still has a title from before the user's last saved name. The app already knows the
 * new name then, and the window's title would bring the old one back for a moment.
 */
internal val ConversationController.windowTitleReplaced: Boolean
    get() = savedGroupName?.let { window.header?.selected?.groupName in it.replaced } == true

/** Remembers a saved [name] until this group's windows show it. */
internal fun ConversationController.recordSavedGroupName(
    name: String,
    previous: String,
) {
    // A direct chat without a name of its own shows its peer, so the window's title is replaced as well.
    val replaced = setOfNotNull(previous, window.header?.selected?.groupName)
    appState.attachedChatList.pendingGroupEdits.recordSaved(conversationAccountIdHex, group.groupIdHex, name, replaced)
}

/**
 * Ends the wait for a saved name when [frame] has a title that is none of the replaced ones, or is the first of a
 * window opened after the save, which is right whatever it says.
 */
internal fun ConversationController.settleSavedGroupName(frame: ConversationWindowFrame) {
    val saved = savedGroupName
    val openedAfterSave = saved != null && window.savedNameAtOpen === saved
    window.savedNameAtOpen = null
    if (saved != null && (openedAfterSave || frame.header.selected.groupName !in saved.replaced)) {
        appState.attachedChatList.pendingGroupEdits.endSaved(conversationAccountIdHex, group.groupIdHex, saved)
    }
}

/** The group name behind a prepared title: empty for an unnamed group, null when the title is not one. */
private val ConversationPresentationFfi.groupName: String?
    get() =
        when (val shown = title) {
            is PresentationTextFfi.Literal -> shown.text
            is PresentationTextFfi.UnnamedGroup -> ""
            PresentationTextFfi.UnavailableConversation -> null
        }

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
            val signedIn =
                appState.accounts.any { !it.signedOut && it.accountIdHex.equals(conversationAccountIdHex, true) }
            when {
                // The text of an earlier save that failed meanwhile is older than what the group has now.
                saved -> edits.takeUnsaved(conversationAccountIdHex, groupIdHex)
                signedIn -> edits.keepUnsaved(conversationAccountIdHex, groupIdHex, draft)
            }
        }
    }
}
