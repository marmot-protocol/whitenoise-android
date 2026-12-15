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
 * Removes every value of each owner [remove] accepts; device values and unrecognized keys stay. Nothing is removed
 * when [current] is false under the commit lock, so a stale caller can check its token there instead of holding a
 * monitor across this suspending edit.
 */
internal suspend fun ScopedSettingsStore.removeOwners(
    current: () -> Boolean = { true },
    remove: (SettingOwner) -> Boolean,
): Result<Unit> =
    edit { snapshot, _ ->
        if (!current()) return@edit null
        val removed =
            snapshot.keys.filterTo(mutableSetOf()) { ScopedPreferenceKey.parse(it)?.owner?.let(remove) == true }
        ScopedSettingsEdit(removes = removed).takeIf { removed.isNotEmpty() }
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
