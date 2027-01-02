package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.flow.MutableStateFlow

/** One pre-journal collection attempt, invalidated by removal of its account or conversation. */
internal class CollectionAdmission(
    val accountRef: String,
    val groupIdHex: String,
)

/** Tracks temporary admission permits under the registry lock so deletion cannot race a new journal write. */
internal class CollectionAdmissionFence(
    private val lock: Any,
) {
    private val preparing = mutableSetOf<CollectionAdmission>()
    private val lastRemoval = mutableMapOf<Pair<String, String?>, Long>()

    /** Wake a locked recovery when its account or chat is removed, without exposing any identifiers. */
    val removalRevision = MutableStateFlow(0L)

    /** Captures the destination before staging begins. */
    fun begin(
        accountRef: String,
        groupIdHex: String,
    ): CollectionAdmission = synchronized(lock) { CollectionAdmission(accountRef, groupIdHex).also(preparing::add) }

    /** Consumes exactly the attempt named by the operation, if its destination still owns it. */
    fun accept(
        admission: CollectionAdmission,
        operation: AttachmentCollectionOperation,
    ): Boolean =
        synchronized(lock) {
            admission.accountRef == operation.accountRef &&
                admission.groupIdHex == operation.groupIdHex &&
                preparing.remove(admission)
        }

    /** Releases an absent, aborted, or already-consumed staging attempt. */
    fun release(admission: CollectionAdmission) {
        synchronized(lock) { preparing.remove(admission) }
    }

    /** Whether a collection send for [accountRef] and [groupIdHex] is still preparing before admission. */
    fun hasPending(
        accountRef: String,
        groupIdHex: String,
    ): Boolean = synchronized(lock) { preparing.any { it.accountRef == accountRef && it.groupIdHex == groupIdHex } }

    /** A successor might be removed after handover but before its id becomes known. */
    fun removedSince(
        accountRef: String,
        groups: Set<String>,
        revision: Long,
    ): Boolean =
        synchronized(lock) {
            (lastRemoval[accountRef to null] ?: 0L) > revision ||
                groups.any { (lastRemoval[accountRef to it] ?: 0L) > revision }
        }

    /** Always stop staged work, but fence off returning words only when the chat or account was removed. */
    fun invalidate(
        accountRef: String,
        groupIdHex: String? = null,
        removed: Boolean,
    ) {
        synchronized(lock) {
            if (removed) {
                val next = removalRevision.value + 1
                lastRemoval[accountRef to groupIdHex] = next
                removalRevision.value = next
            }
            preparing.removeAll { it.accountRef == accountRef && (groupIdHex == null || it.groupIdHex == groupIdHex) }
        }
    }
}
