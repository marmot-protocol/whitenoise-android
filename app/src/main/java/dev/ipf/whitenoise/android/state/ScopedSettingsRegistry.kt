package dev.ipf.whitenoise.android.state

/**
 * Every scoped setting. The legacy migrations, the account Chat defaults page, the chat settings rows, Settings search
 * and ScopedSettingsCoverageTest all read this list, so a new setting is one entry here plus its feature's read.
 */
internal val SCOPED_SETTINGS: List<ScopedSettingSpec<*>> = listOf(WIDE_GROUP_MESSAGES)

/** The stored key of every registered setting. */
internal val SCOPED_SETTING_KEYS: List<SettingKey<*>> = SCOPED_SETTINGS.map { it.key }
