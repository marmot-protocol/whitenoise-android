package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/** Version 3 replaces stacked transport and cost gates with independent switches. */
private const val MATRIX_VERSION = 3
private const val MATRIX_VERSION_KEY_SUFFIX = ":version"
private const val NOTICE_SUFFIX = ":mobile_notice"

/** Preserve each customized route, including mobile plans that only allowed unmetered traffic. */
internal fun MediaAutoDownloadMatrix.independentRows(): MediaAutoDownloadMatrix {
    val inherited = mutableSetOf<MediaAutoDownloadType>()
    val allowed = mutableSetOf<Pair<MediaAutoDownloadType, MediaAutoDownloadNetwork>>()
    val limited = mutableSetOf<Pair<MediaAutoDownloadType, MediaAutoDownloadNetwork>>()
    for (type in MediaAutoDownloadType.entries) {
        val metered = isEnabled(type, MediaAutoDownloadNetwork.Metered)
        if (isEnabled(type, MediaAutoDownloadNetwork.WiFi)) {
            allowed.add(type to MediaAutoDownloadNetwork.WiFi)
            if (metered) allowed.add(type to MediaAutoDownloadNetwork.Metered)
        } else if (metered) {
            inherited.add(type)
        }
        if (isEnabled(type, MediaAutoDownloadNetwork.Mobile)) {
            allowed.add(type to MediaAutoDownloadNetwork.Mobile)
            if (!metered) limited.add(type to MediaAutoDownloadNetwork.Mobile)
            if (isEnabled(type, MediaAutoDownloadNetwork.Roaming)) {
                allowed.add(type to MediaAutoDownloadNetwork.Roaming)
                if (!metered) limited.add(type to MediaAutoDownloadNetwork.Roaming)
            }
        }
    }
    return MediaAutoDownloadMatrix(allowed, limited, inherited)
}

/** Stage the notice with the new defaults even if a background worker migrates the account first. */
@Synchronized
internal fun migratedMediaAutoDownloadMatrix(
    preferences: SharedPreferences,
    matrixKey: String,
    stored: MediaAutoDownloadMatrix,
): MediaAutoDownloadMatrix {
    val version = preferences.getInt(matrixKey + MATRIX_VERSION_KEY_SUFFIX, 1)
    if (version >= MATRIX_VERSION) {
        return preferences.getString(matrixKey, null)?.let(MediaAutoDownloadMatrix::fromPreference) ?: stored
    }
    val defaults =
        if (version == 1) {
            stored == MediaAutoDownloadMatrix.LEGACY_METERED_IMAGE_DEFAULT
        } else {
            stored == MediaAutoDownloadMatrix.DEFAULT
        }
    val migrated = if (defaults) MediaAutoDownloadMatrix.DEFAULT else stored.independentRows()
    val editor = editMediaAutoDownloadMatrix(preferences.edit(), matrixKey, migrated)
    if (defaults) editor.putBoolean(matrixKey + NOTICE_SUFFIX, true)
    editor.apply()
    return migrated
}

/** Consume only from a visible account, never from the worker that first read its settings. */
internal fun SharedPreferences.consumeMobileDownloadNotice(matrixKey: String): Boolean {
    val key = matrixKey + NOTICE_SUFFIX
    if (!getBoolean(key, false)) return false
    edit().remove(key).apply()
    return true
}

/**
 * Persists a seeded or edited matrix together with the current schema version.
 *
 * Stamping the version on every write is what keeps [migratedMediaAutoDownloadMatrix] off an
 * account that has already been seeded or edited, so a deliberate metered opt-in survives a
 * restart even when the resulting cells happen to match the old default.
 */
internal fun persistMediaAutoDownloadMatrix(
    preferences: SharedPreferences,
    matrixKey: String,
    matrix: MediaAutoDownloadMatrix,
) {
    editMediaAutoDownloadMatrix(preferences.edit(), matrixKey, matrix).apply()
}

/** Adds one matrix and its schema stamp to a caller-owned durable editor transaction. */
internal fun editMediaAutoDownloadMatrix(
    editor: SharedPreferences.Editor,
    matrixKey: String,
    matrix: MediaAutoDownloadMatrix,
): SharedPreferences.Editor =
    editor
        .putInt(matrixKey + MATRIX_VERSION_KEY_SUFFIX, MATRIX_VERSION)
        .putString(matrixKey, matrix.toPreference())
