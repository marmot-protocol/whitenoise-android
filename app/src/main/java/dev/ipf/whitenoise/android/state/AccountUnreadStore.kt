package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal data class VersionedAccountUnreadValue(
    val value: AccountUnreadValue,
    val revision: Long?,
)

internal data class AccountUnreadPublication(
    val values: Map<String, VersionedAccountUnreadValue>,
    val writtenRefs: Set<String>,
)

/** Owns synchronized unread freshness, revisions, and observable publication. */
internal class AccountUnreadStore(
    private val onAccountChanged: (String) -> Unit = {},
) {
    private val lock = Any()

    // staleness-exempt: per-account evidence order, not a latest-wins publication fence.
    private var revision = 0L
    private val revisions = mutableMapOf<String, Long>()
    private val refreshes = StalenessGuard()

    var values by mutableStateOf<Map<String, AccountUnreadValue>>(emptyMap())
        private set

    val retainedCounts: Map<String, ULong>
        get() = values.mapValues { (_, value) -> value.unreadCount }

    fun updateCount(
        accountRef: String?,
        unreadCount: ULong,
    ) {
        val ref = accountRef?.takeIf { it.isNotBlank() } ?: return
        updateValue(ref) { previous ->
            AccountUnreadValue(
                unreadCount = unreadCount,
                freshness = AccountUnreadFreshness.CONFIRMED,
                hasManualUnread = previous?.hasManualUnread,
            )
        }
    }

    fun updateProjection(
        accountRef: String?,
        unreadCount: ULong,
        hasManualUnread: Boolean,
    ) {
        val ref = accountRef?.takeIf { it.isNotBlank() } ?: return
        updateValue(ref) {
            AccountUnreadValue(unreadCount, AccountUnreadFreshness.CONFIRMED, hasManualUnread)
        }
    }

    /** Returns the latest monotonic evidence revision recorded for [accountRef]. */
    fun revisionFor(accountRef: String): Long = synchronized(lock) { revisions[accountRef] ?: 0L }

    /** Updates [accountRef]'s unread state atomically and notifies observers when the value changes. */
    fun updateValue(
        accountRef: String,
        transform: (AccountUnreadValue?) -> AccountUnreadValue,
    ) {
        val changed =
            synchronized(lock) {
                val previous = values[accountRef]
                val next = transform(previous)
                revision += 1L
                revisions[accountRef] = revision
                (previous != next).also { if (it) values = values + (accountRef to next) }
            }
        if (changed) onAccountChanged(accountRef)
    }

    fun snapshot(): Map<String, VersionedAccountUnreadValue> = synchronized(lock) { snapshotLocked() }

    /** Invalidates bulk refreshes and marks one account's count as provisional. */
    fun markUnknown(accountRef: String) {
        val changed =
            synchronized(lock) {
                refreshes.advance()
                val previous = values[accountRef]
                val unknown =
                    AccountUnreadValue(
                        unreadCount = previous?.unreadCount ?: 0uL,
                        freshness = AccountUnreadFreshness.UNKNOWN,
                        hasManualUnread = previous?.hasManualUnread,
                    )
                // The mutation behind this call is per-account evidence: advance
                // the account's revision so an exact fold snapshotted before the
                // mutation can no longer pass publishExactIfUnchanged and restore
                // the pre-mutation CONFIRMED value. A fold started after this call
                // snapshots the new revision and publishes normally.
                revision += 1L
                revisions[accountRef] = revision
                (previous != unknown).also { if (it) values = values + (accountRef to unknown) }
            }
        if (changed) onAccountChanged(accountRef)
    }

    /** Merges an authoritative bulk result when both its lifetime and per-account evidence remain current. */
    fun publishRefresh(
        previous: Map<String, VersionedAccountUnreadValue>,
        refreshed: Map<String, AccountUnreadValue>,
        generation: Long,
    ): AccountUnreadPublication {
        val changedRefs = mutableListOf<String>()
        val publication =
            synchronized(lock) {
                if (!refreshes.isCurrent(generation)) {
                    return@synchronized AccountUnreadPublication(snapshotLocked(), emptySet())
                }
                val current = snapshotLocked()
                val merged = linkedMapOf<String, VersionedAccountUnreadValue>()
                val writtenRefs = mutableSetOf<String>()
                refreshed.forEach { (ref, value) ->
                    val currentValue = current[ref]
                    if (currentValue?.revision != previous[ref]?.revision) {
                        currentValue?.let { merged[ref] = it }
                    } else {
                        revision += 1L
                        merged[ref] = VersionedAccountUnreadValue(value, revision)
                        writtenRefs += ref
                    }
                }
                // Preserve accounts added by a newer list refresh, while allowing
                // accounts absent from this authoritative pass to be removed.
                current.forEach { (ref, value) ->
                    if (ref !in previous && ref !in merged) merged[ref] = value
                }
                val mergedValues = merged.mapValues { (_, versioned) -> versioned.value }
                if (values != mergedValues) {
                    (values.keys + mergedValues.keys).forEach { ref ->
                        if (values[ref] != mergedValues[ref]) changedRefs += ref
                    }
                    values = mergedValues
                }
                revisions.clear()
                merged.forEach { (ref, versioned) ->
                    versioned.revision?.let { revisions[ref] = it }
                }
                AccountUnreadPublication(merged, writtenRefs)
            }
        changedRefs.forEach(onAccountChanged)
        return publication
    }

    /** Starts a latest-wins bulk unread refresh and returns its publication token. */
    fun beginRefresh(): Long =
        synchronized(lock) {
            refreshes.advance()
        }

    /** Reports whether [generation] still owns the bulk unread publication. */
    fun isRefreshCurrent(generation: Long): Boolean = synchronized(lock) { refreshes.isCurrent(generation) }

    /** Publishes an exact fold for [accountRef] only if no newer evidence landed since [previous]. */
    fun publishExactIfUnchanged(
        accountRef: String,
        previous: VersionedAccountUnreadValue?,
        value: AccountUnreadValue,
    ) {
        val changed =
            synchronized(lock) {
                if (revisions[accountRef] != previous?.revision) return
                revision += 1L
                revisions[accountRef] = revision
                (values[accountRef] != value).also { if (it) values = values + (accountRef to value) }
            }
        if (changed) onAccountChanged(accountRef)
    }

    private fun snapshotLocked(): Map<String, VersionedAccountUnreadValue> =
        values.mapValues { (ref, value) -> VersionedAccountUnreadValue(value, revisions[ref]) }
}

internal fun accountUnreadExactBaseline(
    original: Map<String, VersionedAccountUnreadValue>,
    interim: AccountUnreadPublication,
): Map<String, VersionedAccountUnreadValue> =
    interim.values.toMutableMap().apply {
        interim.values.keys.forEach { ref ->
            if (ref !in interim.writtenRefs) {
                original[ref]?.let { this[ref] = it } ?: remove(ref)
            }
        }
    }
