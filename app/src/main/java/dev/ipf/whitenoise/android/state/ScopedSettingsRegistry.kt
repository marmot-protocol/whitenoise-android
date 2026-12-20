package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.translation.TRANSLATION_ENABLED
import dev.ipf.whitenoise.android.translation.TRANSLATION_TARGET

/**
 * Every scoped setting. The legacy migrations, the account Chat defaults page, the chat settings rows, Settings search
 * and ScopedSettingsCoverageTest all read this list, so a new setting is one entry here plus its feature's read.
 */
internal val SCOPED_SETTINGS: List<ScopedSettingSpec<*>> =
    listOf(
        WIDE_GROUP_MESSAGES,
        LONG_MESSAGE_COLLAPSE,
        HEADER_SHORTCUTS,
        TRANSLATION_ENABLED,
        TRANSLATION_TARGET,
        COMPOSER_TOOLBAR,
        QUICK_REACTIONS,
        TTS_AUTO_READ,
        BUBBLE_COLORS,
    )

/** The stored key of every registered setting. */
internal val SCOPED_SETTING_KEYS: List<SettingKey<*>> = SCOPED_SETTINGS.map { it.key }

/** Legacy preference families each registered scoped setting imports once, keyed by setting ID. */
internal val SCOPED_SETTINGS_MIGRATIONS: Map<String, ScopedSettingsMigration> =
    SCOPED_SETTINGS.mapNotNull { spec -> spec.migration?.let { spec.key.id to it } }.toMap()

/** Whether [key] needs the scoped store's atomic legacy cleanup. */
internal fun isScopedLegacyKey(key: String) =
    SCOPED_SETTINGS_MIGRATIONS.values.any { migration ->
        migration.legacyAccountLabel(key) != null
    }
