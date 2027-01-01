package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A single copyable transcript. Identity keeps a stale Discard from deleting a later dictation. */
internal class RetiredCollectionDictation(
    val target: CollectionRecoveryTarget,
    val text: String,
    val attachmentsChanged: Boolean = false,
) {
    val account = target.account
    val group = target.group
    val upgraded = target.redirected
}

/** Follows MDK's resolved ids while retaining the removal boundary from the original handover. */
internal class CollectionRecoveryTarget(
    val account: String,
    originalGroup: String,
    private val admissions: CollectionAdmissionFence,
) {
    private val revision = admissions.removalRevision.value
    private val groups = linkedSetOf(originalGroup)
    val group: String get() = groups.last()
    val redirected: Boolean get() = groups.size > 1
    val removed: Boolean get() = admissions.removedSince(account, groups, revision)

    /** Move the notice without transferring draft ownership. An old id cannot reverse the chain. */
    fun follow(resolved: String) {
        groups.add(resolved)
    }
}

/** One refused reply. A new attempt gets a fresh check, so a late read cannot take its caption. */
internal class DetachedReplyRecovery(
    val notices: RetiredCollectionDictations,
    val target: CollectionRecoveryTarget,
    val words: String,
    handoff: SelectedMessageDraftContentFfi? = null,
    val restoreDraft: (SelectedMessageDraftContentFfi) -> Unit = {},
) {
    /** Guarded by the notice registry lock, even after the person discards the recovered words. */
    var settled = false

    /** Use the handoff until a successful revision advance replaces it with the post-save shelf. */
    @Volatile var reserved: SelectedMessageDraftContentFfi? = handoff
}

/** Identity distinguishes successive refusals of the same retained upload. */
internal class RefusedReply(
    val recovery: DetachedReplyRecovery,
    val token: String,
) {
    val account = recovery.target.account
    val group = recovery.target.group
}

/** A cache eviction releases files, but only removing the pending send relinquishes its recovery check. */
internal fun ConversationController.withdrawRefusedReply(tempId: String) {
    val notices = appState.attachmentCollections.retiredDictations
    notices.refused.value
        .firstOrNull { it.token == tempId && it.account == conversationAccountRef && it.group == group.groupIdHex }
        ?.let { notices.withdraw(it.recovery) }
}

/** Holds copyable words separately when the original draft is unavailable or its attachments changed. */
internal class RetiredCollectionDictations(
    private val lock: Any,
) {
    private val retired = mutableSetOf<Pair<String, String>>()
    private val pending = MutableStateFlow<List<RetiredCollectionDictation>>(emptyList())
    val words = pending.asStateFlow()

    private val waiting = MutableStateFlow<List<RefusedReply>>(emptyList())
    val refused = waiting.asStateFlow()

    /** Keep the original words out of the UI until the destination is known to have ended. */
    fun defer(
        reply: DetachedReplyRecovery,
        token: String,
    ) {
        synchronized(lock) {
            val target = reply.target
            if (reply.settled || target.removed) return
            if ((target.account to target.group) in retired) {
                settle(reply, retiredChat = true)
            } else {
                waiting.value = waiting.value.filterNot { it.recovery === reply } + RefusedReply(reply, token)
            }
        }
    }

    /** A Retry revokes the previous read before publication. A recovered caption cannot be sent a second time. */
    fun withdraw(reply: DetachedReplyRecovery): Boolean =
        synchronized(lock) {
            waiting.value = waiting.value.filterNot { it.recovery === reply }
            !reply.settled && !reply.target.removed
        }

    /** Only a read that still owns this refusal may settle it. An ordinary live chat keeps Retry. */
    fun confirmRetirement(
        refusal: RefusedReply,
        successor: String? = null,
    ) {
        synchronized(lock) {
            if (refusal in waiting.value) settle(refusal.recovery, retiredChat = true, successor)
        }
    }

    /** Claim the words once and distinguish retirement from an attachment conflict on the original chat. */
    fun settle(
        reply: DetachedReplyRecovery,
        retiredChat: Boolean,
        successor: String? = null,
    ) {
        synchronized(lock) {
            if (!withdraw(reply)) return
            reply.settled = true
            val target = reply.target
            successor?.let(target::follow)
            if (!target.removed) {
                val changed = !retiredChat && !target.redirected
                pending.update { it + RetiredCollectionDictation(target, reply.words, attachmentsChanged = changed) }
                // A conflict can also mean migration while group details are unavailable. Restoration
                // re-reads the original id and only writes to the exact, unchanged reserved shelf.
                reply.reserved?.let(reply.restoreDraft)
            }
        }
    }

    /** Called under the registry lock before retirement cancels any unfinished send. */
    fun retire(
        account: String,
        group: String,
    ) {
        retired += account to group
        waiting.value.filter { it.account == account && it.group == group }.forEach { confirmRetirement(it) }
    }

    /**
     * True when retired or removed, false for an editable draft. With no authoritative group
     * result or terminal timeline mark, null keeps the words pending for another read.
     */
    fun recover(
        target: CollectionRecoveryTarget,
        text: String,
        retiredInStorage: Boolean?,
    ): Boolean? =
        synchronized(lock) {
            val account = target.account
            val group = target.group
            if (target.removed) return true
            if (retiredInStorage == true) retire(account, group)
            when {
                (account to group) in retired -> {
                    pending.update { it + RetiredCollectionDictation(target, text) }
                    true
                }
                retiredInStorage == null -> null
                else -> false
            }
        }

    /** A different chat or selection cannot take the original caption. Only show the words for copying. */
    fun keepSeparate(
        target: CollectionRecoveryTarget,
        text: String,
    ) {
        synchronized(lock) {
            if (!target.removed) {
                val entry = RetiredCollectionDictation(target, text, attachmentsChanged = !target.redirected)
                pending.update { it + entry }
            }
        }
    }

    /** A verified successor can arrive after the send has finished. Keep the same removal fence and identity. */
    fun redirect(
        entry: RetiredCollectionDictation,
        successor: String,
    ) {
        synchronized(lock) {
            if (entry !in pending.value) return
            val target = entry.target
            target.follow(successor)
            if (target.group == successor && successor != entry.group) {
                pending.value =
                    pending.value.mapNotNull {
                        when {
                            it !== entry -> it
                            target.removed -> null
                            else -> RetiredCollectionDictation(target, entry.text)
                        }
                    }
            }
        }
    }

    /** Close and Copy leave the words readable. Only explicit Discard consumes them. */
    fun discard(entry: RetiredCollectionDictation) {
        synchronized(lock) {
            pending.update { words -> words.filterNot { it.target === entry.target } }
        }
    }

    /** Called under the registry lock on deletion, sign-out and wipe. */
    fun forget(
        account: String,
        group: String? = null,
    ) {
        waiting.value = waiting.value.filterNot { it.account == account && (group == null || it.group == group) }
        retired.removeAll { it.first == account && (group == null || it.second == group) }
        pending.update { words -> words.filterNot { it.account == account && (group == null || it.target.removed) } }
    }
}
