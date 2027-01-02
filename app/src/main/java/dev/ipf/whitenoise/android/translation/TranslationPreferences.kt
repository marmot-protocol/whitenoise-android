package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.SharedPreferences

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
    val unavailableProviderTarget: String? = null,
)

/**
 * The composer's per-chat outgoing language and the provider notice acknowledgement. Incoming automatic translation
 * lives in the scoped settings; see [TRANSLATION_ENABLED_SETTING]. No source text, rendition, error, message
 * revision or request identity is persisted.
 */
internal class TranslationPreferences(
    context: Context,
) {
    private val preferences =
        context.applicationContext.getSharedPreferences(
            TRANSLATION_PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )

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

    /** Preserve Offline Translator for installations without a device-wide choice. */
    fun provider(): TranslationProvider = providerSelection().provider

    /** Marks each switch so a request remains invalid even if the user switches back before it finishes. */
    fun providerSelection(): TranslationProviderSelection =
        synchronized(TRANSLATION_PREFERENCES_LOCK) {
            val provider =
                when (savedTarget(TRANSLATION_PROVIDER_KEY)) {
                    PERFECT_TRANSLATOR_PACKAGE -> TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
                    else -> TranslationProvider.OFFLINE_TRANSLATOR
                }
            val revision = runCatching { preferences.getLong(TRANSLATION_PROVIDER_REVISION, 0L) }.getOrDefault(0L)
            TranslationProviderSelection(provider, revision)
        }

    /** The device-wide provider is only changed by the explicit choice in Translate settings. */
    fun selectProvider(provider: TranslationProvider) {
        synchronized(TRANSLATION_PREFERENCES_LOCK) {
            val current = providerSelection()
            if (current.provider == provider) return
            preferences
                .edit()
                .putString(TRANSLATION_PROVIDER_KEY, provider.packageName)
                .putLong(TRANSLATION_PROVIDER_REVISION, current.revision + 1)
                .apply()
        }
    }

    /** Listen until the returned disposer runs. A preference reset also restores the default provider. */
    fun observeProvider(onChanged: () -> Unit): () -> Unit {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == TRANSLATION_PROVIDER_KEY || key == null) onChanged()
            }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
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
        const val OUTGOING_SUFFIX = ":outgoing"
    }
}

/** Provider identity plus the revision of the user's explicit device-wide choice. */
internal data class TranslationProviderSelection(
    val provider: TranslationProvider,
    val revision: Long,
)

private const val TRANSLATION_PROVIDER_KEY = "provider_package"
private const val TRANSLATION_PROVIDER_REVISION = "provider_revision"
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
