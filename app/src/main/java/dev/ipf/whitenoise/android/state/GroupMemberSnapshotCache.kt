package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.core.GroupProjector

private const val MAX_GROUP_MEMBER_SNAPSHOT_CACHE_ENTRIES = 1024

/** Keeps the retained roster seed with the lock shared by registered account-cache cleanup. */
internal class GroupMemberSnapshotCache(
    registry: ScopedCacheRegistry,
) {
    private val lock = Any()
    private val snapshots =
        ScopedCache<String, GroupMemberSnapshot>(
            registry = registry,
            name = "group-member-snapshots",
            maxEntries = MAX_GROUP_MEMBER_SNAPSHOT_CACHE_ENTRIES,
            lock = lock,
        )

    fun read(
        accountRef: String?,
        groupIdHex: String,
    ): GroupMemberSnapshot? {
        val key = groupMemberSnapshotKey(accountRef, groupIdHex) ?: return null
        return snapshots[key]
    }

    fun store(
        accountRef: String?,
        groupIdHex: String,
        members: List<AppGroupMemberRecordFfi>,
    ): GroupMemberSnapshot {
        val snapshot = GroupMemberSnapshot(members)
        val key = groupMemberSnapshotKey(accountRef, groupIdHex) ?: return snapshot
        snapshots.put(key, snapshot)
        return snapshot
    }

    fun removeActiveMember(
        key: String,
        activeAccountIdHex: String?,
    ) {
        synchronized(lock) {
            val current = snapshots[key] ?: return
            snapshots.put(
                key,
                GroupMemberSnapshot(
                    GroupProjector.membersWithoutActiveAccount(current.members, activeAccountIdHex),
                ),
            )
        }
    }
}
