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

/** Chats holding a canonical value for this exact [owner], including a predecessor missing from a fresh group list. */
internal fun ScopedSettingsStore.chatIds(owner: SettingOwner): Set<String> {
    val normalized = ScopedPreferenceKey.normalizedOwner(owner) ?: return emptySet()
    return snapshot.keys.mapNotNullTo(mutableSetOf()) { key ->
        val scope = ScopedPreferenceKey.parse(key)?.scope as? SettingScope.Chat
        scope?.groupIdHex?.takeIf { scope.owner == normalized }
    }
}

/**
 * Moves [owner]'s chat values from [previousId] to its verified successor [currentId] in one commit, together with
 * the chat's pending legacy choices under [owner]'s label. A value already stored on the successor wins. Another
 * account ID bound to the same label keeps its own values. Nothing is written once [current] fails under the lock.
 */
internal suspend fun ScopedSettingsStore.moveChat(
    owner: SettingOwner,
    previousId: String,
    currentId: String,
    migrations: Collection<ScopedSettingsMigration>,
    current: () -> Boolean,
): Result<Unit> {
    val normalized = ScopedPreferenceKey.normalizedOwner(owner)
    val previous = ScopedPreferenceKey.normalizedId(previousId)
    val target = ScopedPreferenceKey.normalizedId(currentId)?.takeIf { it != previous }
    if (normalized == null || previous == null || target == null) return Result.success(Unit)
    val source = SettingScope.Chat(normalized, previous)
    val destination = SettingScope.Chat(normalized, target)
    return edit { snapshot, raw ->
        val puts = mutableMapOf<String, String>()
        val removes = mutableSetOf<String>()
        snapshot.forEach { (key, value) ->
            val parsed = ScopedPreferenceKey.parse(key)
            val moved =
                parsed?.takeIf { it.scope == source }?.let { ScopedPreferenceKey.encode(destination, it.settingId) }
            if (moved != null) {
                if (moved !in snapshot) puts[moved] = value
                removes += key
            }
        }
        val legacyPuts = mutableMapOf<String, Any>()
        migrations.forEach { migration ->
            val from = migration.chatKeys(owner.label, previous).sorted()
            val to = migration.chatKeys(owner.label, target).sorted()
            from.zip(to).forEach { (old, new) ->
                // A string set never held a chat choice and has no typed rewrite here.
                val value = raw[old]?.takeIf { it !is Set<*> } ?: return@forEach
                if (new !in raw) legacyPuts[new] = value
                removes += old
            }
        }
        ScopedSettingsEdit(puts, removes, legacyPuts).takeIf { removes.isNotEmpty() && current() }
    }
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
