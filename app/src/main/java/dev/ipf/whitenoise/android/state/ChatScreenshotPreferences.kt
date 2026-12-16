package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences

/** The device-wide choice to allow screenshots of chats, kept in the app's main preferences. */
internal object ChatScreenshotPreferences {
    private const val KEY_ALLOW = "allow_chat_screenshots"

    /** Whether the stored choice allows screenshots, defaulting to allowed. */
    fun readAllowChatScreenshots(preferences: SharedPreferences): Boolean = preferences.getBoolean(KEY_ALLOW, true)

    /** Reads the device's screenshot choice from the app's preferences. */
    fun readAllowChatScreenshots(context: Context): Boolean {
        val preferences = context.applicationContext.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        return readAllowChatScreenshots(preferences)
    }

    /** Applies the screenshot choice without blocking the caller on disk. */
    fun writeAllowChatScreenshots(
        preferences: SharedPreferences,
        enabled: Boolean,
    ) {
        editAllowChatScreenshots(preferences.edit(), enabled).apply()
    }

    /** Adds the screenshot choice to [editor] for its caller to persist. */
    fun editAllowChatScreenshots(
        editor: SharedPreferences.Editor,
        enabled: Boolean,
    ): SharedPreferences.Editor = editor.putBoolean(KEY_ALLOW, enabled)
}
