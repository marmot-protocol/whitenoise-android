package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/** Read-only access to retired `androidx.security-crypto` stores for one-way import into [KeystoreSecureStore]. */
@Suppress("DEPRECATION")
internal object LegacySecurePreferences {
    fun read(
        context: Context,
        fileName: String,
    ): Map<String, String>? = read(context, fileName, ::openLegacyEncryptedPreferences)

    internal fun read(
        context: Context,
        fileName: String,
        opener: (Context, String) -> SharedPreferences,
    ): Map<String, String>? =
        if (!exists(context, fileName)) {
            null
        } else {
            opener(context, fileName)
                .all
                .mapNotNull { (key, value) -> stringOf(value)?.let { key to it } }
                .toMap()
        }

    internal fun openForImport(
        context: Context,
        fileName: String,
    ): SharedPreferences? = if (exists(context, fileName)) openLegacyEncryptedPreferences(context, fileName) else null

    private fun openLegacyEncryptedPreferences(
        context: Context,
        fileName: String,
    ): SharedPreferences =
        EncryptedSharedPreferences.create(
            context,
            fileName,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    private fun exists(
        context: Context,
        fileName: String,
    ): Boolean = File(File(context.applicationInfo.dataDir, "shared_prefs"), "$fileName.xml").exists()

    private fun stringOf(value: Any?): String? =
        when (value) {
            is String -> value
            is Long, is Int -> value.toString()
            else -> null
        }
}
