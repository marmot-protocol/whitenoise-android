package dev.ipf.whitenoise.android.state

import java.util.Locale

/**
 * The canonical storage key of one scoped setting value, and the only builder of `ss1:` keys:
 *
 * ```text
 * owner   = <labelLength>:<exactLabel>:<accountIdHex>
 * device  = ss1:d:<settingId>
 * account = ss1:a:<owner>:<settingId>
 * chat    = ss1:c:<owner>:<groupIdHex>:<settingId>
 * ```
 *
 * The label is kept exactly (case and spaces included) and length-prefixed in Kotlin string length, so a label
 * holding `:` or prefixing another label can never be confused with it. Account and group IDs are trimmed and
 * lowercased and may not contain `:`; setting IDs are `[a-z0-9_.]`. Parsing accepts only keys this encoder writes.
 */
internal data class ScopedPreferenceKey private constructor(
    val scope: SettingScope,
    val settingId: String,
) {
    /** The account this key belongs to, or null for a device key. */
    val owner: SettingOwner? get() = scope.owner

    /** The stored key string. */
    fun encode(): String =
        buildString {
            append(SCOPED_SETTINGS_KEY_PREFIX)
            when (scope) {
                SettingScope.Device -> append(DEVICE)
                is SettingScope.Account -> append(ACCOUNT).append(SEPARATOR).appendOwner(scope.owner)
                is SettingScope.Chat ->
                    append(CHAT)
                        .append(SEPARATOR)
                        .appendOwner(scope.owner)
                        .append(SEPARATOR)
                        .append(scope.groupIdHex)
            }
            append(SEPARATOR).append(settingId)
        }

    companion object {
        private const val DEVICE = 'd'
        private const val ACCOUNT = 'a'
        private const val CHAT = 'c'
        private const val SEPARATOR = ':'

        /** Whether [id] is `[a-z0-9_.]+`. Checked without a regex because every setting read builds a key. */
        private fun isSettingId(id: String): Boolean {
            if (id.isEmpty()) return false
            return id.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' }
        }

        /** Normalizes [scope]'s identifiers, or returns null when any is blank or cannot be stored unambiguously. */
        fun of(
            scope: SettingScope,
            settingId: String,
        ): ScopedPreferenceKey? {
            if (!isSettingId(settingId)) return null
            val normalized =
                when (scope) {
                    SettingScope.Device -> scope
                    is SettingScope.Account -> normalizedOwner(scope.owner)?.let(SettingScope::Account)
                    is SettingScope.Chat -> {
                        val owner = normalizedOwner(scope.owner)
                        val group = normalizedId(scope.groupIdHex)
                        if (owner != null && group != null) SettingScope.Chat(owner, group) else null
                    }
                }
            return normalized?.let { ScopedPreferenceKey(it, settingId) }
        }

        /** Builds the stored key for [settingId] at [scope], or null when [of] rejects it. */
        fun encode(
            scope: SettingScope,
            settingId: String,
        ): String? = of(scope, settingId)?.encode()

        /** Parses a canonical stored key, or returns null for any other key, including non-canonical spellings. */
        fun parse(key: String): ScopedPreferenceKey? {
            val rest = key.removePrefix(SCOPED_SETTINGS_KEY_PREFIX).takeIf { it.length < key.length }
            if (rest == null || rest.length < 2 || rest[1] != SEPARATOR) return null
            val body = rest.substring(2)
            val parsed =
                when (rest[0]) {
                    DEVICE -> of(SettingScope.Device, body)
                    ACCOUNT -> parseOwned(body, trailingParts = 2)
                    CHAT -> parseOwned(body, trailingParts = 3)
                    else -> null
                }
            return parsed?.takeIf { it.encode() == key }
        }

        /** Parses `<label length>:<label>:<account ID>:...` with [trailingParts] parts after the label. */
        private fun parseOwned(
            body: String,
            trailingParts: Int,
        ): ScopedPreferenceKey? {
            val lengthEnd = body.indexOf(SEPARATOR)
            val lengthText = body.takeIf { lengthEnd > 0 }?.substring(0, lengthEnd)
            val length = lengthText?.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
            // Compared before adding, so a huge stated length cannot overflow into a negative index.
            val labelEnd = length?.takeIf { it < body.length - lengthEnd - 1 }?.let { lengthEnd + 1 + it }
            if (labelEnd == null || labelEnd >= body.length || body[labelEnd] != SEPARATOR) return null
            val label = body.substring(lengthEnd + 1, labelEnd)
            val parts = body.substring(labelEnd + 1).split(SEPARATOR).takeIf { it.size == trailingParts }
            return parts?.let {
                val owner = SettingOwner(label, it[0])
                val scope = if (trailingParts == 2) SettingScope.Account(owner) else SettingScope.Chat(owner, it[1])
                of(scope, it.last())
            }
        }

        /** [owner] with its account ID normalized, or null when the label is blank or the ID unusable. */
        fun normalizedOwner(owner: SettingOwner): SettingOwner? {
            val accountId = normalizedId(owner.accountIdHex)
            return if (owner.label.isNotBlank() && accountId != null) SettingOwner(owner.label, accountId) else null
        }

        /** Trimmed lowercase identifier, matching the existing account and group hex convention. */
        fun normalizedId(value: String): String? =
            if (value.isNotEmpty() && value.all { it in 'a'..'z' || it in '0'..'9' }) {
                value // Already canonical, as nearly every caller's ID is.
            } else {
                value
                    .trim()
                    .lowercase(Locale.ROOT)
                    .takeIf { it.isNotEmpty() && SEPARATOR !in it && it.none(Char::isWhitespace) }
            }

        /** Appends [owner] as `<label length>:<label>:<account ID>`, so any label text decodes unambiguously. */
        private fun StringBuilder.appendOwner(owner: SettingOwner): StringBuilder =
            append(owner.label.length)
                .append(SEPARATOR)
                .append(owner.label)
                .append(SEPARATOR)
                .append(owner.accountIdHex)
    }
}
