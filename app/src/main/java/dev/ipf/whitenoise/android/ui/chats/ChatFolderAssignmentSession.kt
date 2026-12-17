package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.listSaver
import dev.ipf.whitenoise.android.state.ChatFolderPreferences

/** A caller-scoped multi-folder draft; only explicitly touched manual membership is committed. */
internal class ChatFolderAssignmentSession(
    private val account: String,
    targets: List<String>,
    private val store: ChatFolderPreferences,
    private val draft: ChatFolderAssignmentDraft,
    private val runtime: Int,
    private val current: () -> Boolean,
) {
    private val targetIds = targets.map { it.trim().lowercase() }.filter(String::isNotEmpty).distinct()
    private var active = true
    val intents get() = draft.intents

    /** A closing or replaced picker cannot revive writes through an already captured callback. */
    fun isCurrent(): Boolean = active && isAvailable()

    /** Keeps exit decoration mounted without granting closing callbacks permission to write. */
    fun isAvailable(): Boolean {
        val sameTargets = targetIds.isNotEmpty() && draft.matches(account, runtime, targetIds)
        return current() && sameTargets
    }

    /** Captures one desired manual-membership state; rule-derived membership is not edited. */
    fun choose(
        folderId: String,
        include: Boolean,
    ) {
        if (isCurrent() && store.foldersFor(account).any { it.id == folderId }) intents[folderId] = include
    }

    /** Saves touched intents against current folder existence, preserving unrelated/manual and rule state. */
    @Suppress("ReturnCount") // Each native write needs an immediate owner/existence/readback failure exit.
    fun save(): Boolean {
        if (!isCurrent()) return false
        val desired = intents.toMap()
        if (desired.keys.any { id -> store.foldersFor(account).none { it.id == id } }) return false
        for ((folder, include) in desired) {
            for (chat in targetIds) {
                if (!isCurrent() || store.foldersFor(account).none { it.id == folder }) return false
                store.setChatInFolder(account, folder, chat, include)
                if ((chat in store.membershipFor(account, folder)) != include) return false
            }
        }
        active = false
        return true
    }

    /** Leaves before invoking the caller, so same-frame Save/selection replays cannot write. */
    fun leave(action: () -> Unit) {
        if (!isCurrent()) return
        active = false
        action()
    }

    /** Disposes presentation without modifying any persisted memberships. */
    fun dispose() {
        active = false
    }
}

/** Saved picker intent carries its original owner, so Activity restoration cannot retarget local edits. */
internal class ChatFolderAssignmentDraft(
    val account: String,
    val runtime: Int,
    targets: List<String>,
    initialIntents: Map<String, Boolean> = emptyMap(),
) {
    val targets =
        targets
            .map { it.trim().lowercase() }
            .filter(String::isNotEmpty)
            .distinct()
            .sorted()
    val intents = mutableStateMapOf<String, Boolean>().apply { putAll(initialIntents) }

    /** Account/runtime and the full canonical target set must still match before any draft is usable. */
    fun matches(
        account: String,
        runtime: Int,
        targets: List<String>,
    ): Boolean =
        this.account == account &&
            this.runtime == runtime &&
            this.targets ==
            targets
                .map { it.trim().lowercase() }
                .filter(String::isNotEmpty)
                .distinct()
                .sorted()

    companion object {
        private const val SavedHeaderSize = 3

        /** Only account labels, chat/folder identifiers and Boolean membership intents enter saved state. */
        val saver =
            listSaver<ChatFolderAssignmentDraft, String>(
                save = { draft ->
                    listOf(draft.account, draft.runtime.toString(), draft.targets.size.toString()) + draft.targets +
                        draft.intents.flatMap { (folder, include) -> listOf(folder, include.toString()) }
                },
                restore = { saved ->
                    val count = saved[2].toInt()
                    ChatFolderAssignmentDraft(
                        saved[0],
                        saved[1].toInt(),
                        saved.drop(SavedHeaderSize).take(count),
                        saved.drop(SavedHeaderSize + count).chunked(2).associate { it[0] to it[1].toBooleanStrict() },
                    )
                },
            )
    }
}
