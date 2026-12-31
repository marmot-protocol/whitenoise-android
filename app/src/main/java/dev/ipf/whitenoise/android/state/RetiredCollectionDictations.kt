package dev.ipf.whitenoise.android.state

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

/** Holds copyable words separately when the original draft is unavailable or its attachments changed. */
internal class RetiredCollectionDictations(
    private val lock: Any,
) {
    private val retired = mutableSetOf<Pair<String, String>>()
    private val pending = MutableStateFlow<List<RetiredCollectionDictation>>(emptyList())
    val words = pending.asStateFlow()

    /** Called under the registry lock before retirement cancels any unfinished send. */
    fun retire(
        account: String,
        group: String,
    ) {
        retired += account to group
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
        retired.removeAll { it.first == account && (group == null || it.second == group) }
        pending.update { words -> words.filterNot { it.account == account && (group == null || it.target.removed) } }
    }
}
