package dev.ipf.whitenoise.android.state

/**
 * Whether opening a chat reads its unread messages aloud. A chat inherits its account's value, which inherits the
 * device's; the factory default is off. The speech engine and its trust stay device-wide.
 */
internal val TTS_AUTO_READ_SETTING =
    SettingKey(
        id = "tts_auto_read",
        codec = BooleanSettingCodec,
        default = { false },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/** A chat's choice in the legacy auto-read file. */
enum class TtsAutoReadOverride {
    ON,
    OFF,
}

/** The legacy auto-read file's chat choices, keyed `<trimmedAccount>|<lowercaseGroupId>`. */
data class TtsAutoReadPreferenceState(
    val overrides: Map<String, TtsAutoReadOverride> = emptyMap(),
)

/**
 * Captures the policy generation used by one pending auto-read projection. Any committed auto-read change revokes it,
 * including Off then On before the projection runs.
 */
internal fun WhiteNoiseAppState.captureTtsAutoReadPolicy(groupIdHex: String): () -> Boolean {
    val guard = readAloud.ttsAutoReadPolicyGuard
    val policy = guard.capture()
    return { guard.isCurrent(policy) && isConversationAutoRead(groupIdHex) }
}

/** Scopes the auto-read session key to one account and conversation. */
internal fun ttsAutoReadKey(
    account: String?,
    group: String,
): String? = account?.let { "$it|${group.lowercase()}" }
