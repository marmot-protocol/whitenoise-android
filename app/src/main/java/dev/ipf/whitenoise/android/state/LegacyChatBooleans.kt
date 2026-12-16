package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/**
 * Legacy per-chat booleans stored as `<prefix><trimmedAccount>:<lowercaseGroupId>`, read only to import them into
 * [setting]. Every account whose label trims to a key's label read that key, so each of them keeps its value. A
 * non-boolean value stays for residue cleanup.
 */
internal class LegacyChatBooleans(
    private val prefix: String,
    private val setting: SettingKey<Boolean>,
) {
    /** [owner]'s chat choices from [raw], each legacy key retired in the import commit. */
    fun import(
        raw: Map<String, *>,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport {
        val account = owner.label.trim()
        val claimants = (owners + owner).filter { it.label.trim() == account }.distinct()
        val values = mutableMapOf<String, String>()
        val retire = mutableSetOf<String>()
        raw.forEach { (legacy, value) ->
            val group = group(legacy, account)
            val keys = group?.let { claimants.mapNotNull { chatKey(SettingScope.Chat(it, group)) } }.orEmpty()
            if (keys.isNotEmpty() && value is Boolean) {
                keys.forEach { values[it] = BooleanSettingCodec.encode(value) }
                retire += legacy
            }
        }
        return LegacyImport(values, retire)
    }

    /** The legacy key that held chat [groupIdHex]'s choice under account [label]. */
    fun keys(
        label: String,
        groupIdHex: String,
    ): Set<String> = normalizedLowerHex(groupIdHex)?.let { setOf("$prefix${label.trim()}:$it") }.orEmpty()

    /** Groups holding a pending legacy choice under [accountRef]'s trimmed label, found for a group upgrade. */
    fun groupIds(
        preferences: SharedPreferences,
        accountRef: String?,
    ): Set<String> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        val accountPrefix = "$prefix$account:"
        return preferences.all.keys
            .filter { it.startsWith(accountPrefix) }
            .mapNotNullTo(mutableSetOf()) { normalizedLowerHex(it.removePrefix(accountPrefix)) }
    }

    /** Extracts the historical trimmed label from a legacy chat key. */
    fun accountLabel(legacy: String): String? =
        legacy
            .takeIf { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.substringBeforeLast(':', "")
            ?.takeIf(String::isNotEmpty)

    /** The canonical key for the imported chat choice at [scope], or null if its identifiers are unusable. */
    private fun chatKey(scope: SettingScope.Chat): String? {
        val id = setting.id
        return ScopedPreferenceKey.encode(scope, id)
    }

    /** The group of a legacy chat key written for trimmed label [account], or null for any other key. */
    private fun group(
        legacy: String,
        account: String,
    ): String? = legacy.takeIf { accountLabel(it) == account }?.substringAfterLast(':')
}
