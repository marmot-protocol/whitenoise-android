package dev.ipf.whitenoise.android.translation

import android.content.Context

internal const val TRANSLATION_PREFERENCES_NAME = "translation_choices"
internal val TRANSLATION_PREFERENCES_LOCK = Any()

/** Per-chat keys are `chat:<account length>:<account>:<group>`, plus `:target` and `:outgoing` variants. */
internal const val TRANSLATION_CHAT_KEY_PREFIX = "chat:"

/**
 * [target] is a reviewed engine target, or null when the saved target is outside the catalog. A null target
 * pauses automatic translation until the person chooses again, instead of substituting another language.
 */
internal data class TranslationChoice(
    val enabled: Boolean,
    val target: String?,
)

/**
 * The composer's per-chat outgoing language and the provider notice acknowledgement. Incoming automatic translation
 * lives in the scoped settings; see [TRANSLATION_ENABLED_SETTING]. No source text, rendition, error, revision or
 * request identity is persisted.
 */
internal class TranslationPreferences(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(
            TRANSLATION_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )

    init {
        resetLegacyAutomaticChoices()
    }

    /**
     * Earlier previews enabled automatic translation without the provider logging notice. [TranslationLegacyImport]
     * applies the same rule, so an import before or after this reset reads the same choices.
     */
    private fun resetLegacyAutomaticChoices() {
        synchronized(TRANSLATION_PREFERENCES_LOCK) {
            val noticeVersion = runCatching { preferences.getInt(PRIVACY_NOTICE_VERSION, 0) }.getOrDefault(0)
            if (noticeVersion >= CURRENT_PRIVACY_NOTICE) return
            val edit = preferences.edit().putInt(PRIVACY_NOTICE_VERSION, CURRENT_PRIVACY_NOTICE)
            if (preferences.contains("global")) edit.putBoolean("global", false)
            preferences.all.forEach { (key, value) ->
                if (key.startsWith("chat:") && !key.endsWith(":target") && value == "ON") edit.putString(key, "OFF")
            }
            edit.apply()
        }
    }

    /**
     * The language this chat's composer last translated outgoing text into, or null until chosen. It is kept
     * apart from the incoming target: people usually read in their own language and write in the chat's.
     */
    fun outgoingTarget(
        account: String,
        group: String,
    ): String? =
        savedTarget(key(account, group) + OUTGOING_SUFFIX)
            ?.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget)

    /** Saves [target] as this chat's outgoing composer language; only catalog languages are accepted. */
    fun setOutgoingTarget(
        account: String,
        group: String,
        target: String,
    ) {
        require(OfflineTranslatorLanguageCatalog.supportsTarget(target))
        val key = key(account, group) + OUTGOING_SUFFIX
        synchronized(TRANSLATION_PREFERENCES_LOCK) {
            preferences.edit().putString(key, target).apply()
        }
    }

    /**
     * Whether this install accepted the provider logging notice for the current notice version. The composer and
     * the message menu's Translate both ask once before their first request, wherever they are opened.
     */
    fun providerNoticeAccepted(): Boolean {
        val accepted = runCatching { preferences.getInt(PROVIDER_NOTICE_VERSION, 0) }.getOrDefault(0)
        return accepted >= CURRENT_PRIVACY_NOTICE
    }

    /** Records that the current notice version was accepted, so neither entry point asks again. */
    fun acceptProviderNotice() {
        preferences.edit().putInt(PROVIDER_NOTICE_VERSION, CURRENT_PRIVACY_NOTICE).apply()
    }

    /** The raw saved code, `""` for a value of the wrong type, or null when nothing is saved. */
    private fun savedTarget(key: String): String? = runCatching { preferences.getString(key, null) }.getOrElse { "" }

    private fun key(
        account: String,
        group: String,
    ): String {
        require(account.isNotBlank() && group.isNotBlank())
        return "$TRANSLATION_CHAT_KEY_PREFIX${account.length}:$account:$group"
    }

    private companion object {
        const val PRIVACY_NOTICE_VERSION = "privacy_notice_version"
        const val OUTGOING_SUFFIX = ":outgoing"
    }
}

private const val CURRENT_PRIVACY_NOTICE = 1

// The stored name predates the message menu sharing this notice; renaming it would ask everyone again.
private const val PROVIDER_NOTICE_VERSION = "composer_privacy_notice_version"

/** Reads whether the one-time provider logging notice was accepted without registering a preferences listener. */
internal fun isTranslationProviderNoticeAccepted(context: Context): Boolean =
    runCatching {
        context.applicationContext
            .getSharedPreferences(TRANSLATION_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getInt(PROVIDER_NOTICE_VERSION, 0) >= CURRENT_PRIVACY_NOTICE
    }.getOrDefault(false)
