package dev.ipf.whitenoise.android.state

/** Distinct chats of [owner] holding an explicit valid value for any of [keys], equal-to-parent values included. */
internal fun ScopedSettingsStore.overrideCount(
    owner: SettingOwner,
    keys: Set<SettingKey<*>>,
): Int {
    val normalized = ScopedPreferenceKey.normalizedOwner(owner) ?: return 0
    val byId = keys.associateBy { it.id }
    return snapshot.entries
        .mapNotNullTo(mutableSetOf()) { (stored, value) ->
            val parsed = ScopedPreferenceKey.parse(stored)
            val scope = parsed?.scope as? SettingScope.Chat
            val key = parsed?.let { byId[it.settingId] }
            scope?.groupIdHex?.takeIf { scope.owner == normalized && key?.codec?.decode(value) != null }
        }.size
}

/**
 * Removes settings belonging to accounts accepted by [match]. An explicit wipe preserves an unimported choice
 * for any loaded owner who shared its old key. Retention's [current] check runs under the commit lock.
 */
internal suspend fun ScopedSettingsStore.removeOwners(
    match: AccountResidueMatch,
    migrations: Collection<ScopedSettingsMigration>,
    current: () -> Boolean = { true },
    currentOwners: () -> List<SettingOwner>,
): Result<Unit> =
    edit { snapshot, raw ->
        val removed =
            snapshot.keys.filter { key ->
                val owner = ScopedPreferenceKey.parse(key)?.owner
                owner != null && match.owner(owner.label, owner.accountIdHex)
            }
        val survivors =
            if (match.departed) currentOwners().filterNot { match.owner(it.label, it.accountIdHex) } else emptyList()
        val legacy = migrations.map { it.accountRemovalEdit(snapshot, raw, match, survivors) }
        val keys = (removed + legacy.flatMap { it.removes }).toSet()
        if (keys.isEmpty() || !current()) return@edit null
        ScopedSettingsEdit(puts = legacy.flatMap { it.puts.entries }.associate { it.toPair() }, removes = keys)
    }

/**
 * Removes every chat value for [groupIdHex] under account [label], whichever account ID it was bound to, and the
 * stored [legacy] keys in the same commit.
 */
internal suspend fun ScopedSettingsStore.removeChat(
    label: String,
    groupIdHex: String,
    legacy: Set<String> = emptySet(),
): Result<Unit> {
    val group = ScopedPreferenceKey.normalizedId(groupIdHex) ?: return Result.success(Unit)
    return edit { snapshot, raw ->
        val removed =
            snapshot.keys.filterTo(mutableSetOf()) { stored ->
                val scope = ScopedPreferenceKey.parse(stored)?.scope as? SettingScope.Chat
                scope != null && scope.owner.label == label && scope.groupIdHex == group
            } + legacy.filter { it in raw }
        ScopedSettingsEdit(removes = removed).takeIf { removed.isNotEmpty() }
    }
}
