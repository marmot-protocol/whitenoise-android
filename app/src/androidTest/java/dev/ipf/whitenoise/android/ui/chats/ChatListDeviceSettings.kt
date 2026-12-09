package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry

private const val CHAT_FOLDERS_PREFERENCES = "whitenoise.chat_folders"
private const val APP_PREFERENCES = "whitenoise"
private const val PULL_UNREAD_KEY = "pull_unread"

/**
 * The device state a chat-list device test changes: animator scale on, no chat folders and the app's pull-to-unread
 * choice. [apply] saves each before changing it and [restore] puts every saved value back, so a run leaves the
 * device's own folders, gesture choice and animation setting as it found them.
 */
internal class ChatListDeviceSettings(
    private val context: Context,
) {
    private var animationScale: String? = null
    private var animationScaleSaved = false
    private var folders: SavedPreferences? = null
    private var pullUnread: SavedPreferences? = null

    /** Turns animations on for the motion under test and starts from no chat folders. */
    fun apply() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
        animationScale = Settings.Global.getString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        animationScaleSaved = true
        check(Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f))
        pullUnread = SavedPreferences(preferences(APP_PREFERENCES), setOf(PULL_UNREAD_KEY))
        folders = SavedPreferences(preferences(CHAT_FOLDERS_PREFERENCES), keys = null)
        check(preferences(CHAT_FOLDERS_PREFERENCES).edit().clear().commit())
    }

    /**
     * Puts back whatever [apply] saved, even after it failed partway, then drops the shell permission it adopted.
     * Every step runs; the first failure is rethrown at the end.
     */
    fun restore() {
        val steps =
            listOf(
                { folders?.restore() },
                { pullUnread?.restore() },
                {
                    if (animationScaleSaved) {
                        val scale = Settings.Global.ANIMATOR_DURATION_SCALE
                        check(Settings.Global.putString(context.contentResolver, scale, animationScale))
                    }
                },
                { InstrumentationRegistry.getInstrumentation().uiAutomation.dropShellPermissionIdentity() },
            )
        steps.mapNotNull { step -> runCatching { step() }.exceptionOrNull() }.firstOrNull()?.let { throw it }
    }

    private fun preferences(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)
}

/** The values of [keys] in [preferences], or of every key when [keys] is null, as they were when this was made. */
private class SavedPreferences(
    private val preferences: SharedPreferences,
    private val keys: Set<String>?,
) {
    private val values: Map<String, Any?> = preferences.all.filterKeys { keys == null || it in keys }

    /** Removes what the test added under the saved keys and writes the saved values back. */
    fun restore() {
        val edit = preferences.edit()
        (keys ?: preferences.all.keys).forEach(edit::remove)
        values.forEach { (key, value) ->
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is String -> edit.putString(key, value)
                is Set<*> -> edit.putStringSet(key, value as Set<String>)
                else -> Unit
            }
        }
        check(edit.commit())
    }
}
