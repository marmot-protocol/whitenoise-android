package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** Null outside onboarding, including signed-in pages temporarily losing an account during teardown. */
internal val LocalFirstRunSettings = staticCompositionLocalOf<FirstRunSettingsAccess?> { null }

/** Search, restored destinations and row navigation must agree on what works before setup. */
internal data class FirstRunSettingsAccess(
    val runtimeReady: Boolean,
) {
    fun allows(detail: SettingsDetail?): Boolean =
        when (detail) {
            null,
            SettingsDetail.Appearance,
            SettingsDetail.Chats,
            SettingsDetail.Gestures,
            SettingsDetail.Composer,
            SettingsDetail.ChatHeader,
            SettingsDetail.VoiceLanguage,
            SettingsDetail.Language,
            SettingsDetail.VoiceNotes,
            SettingsDetail.TextToSpeech,
            SettingsDetail.Dictation,
            SettingsDetail.Translation,
            SettingsDetail.Notifications,
            SettingsDetail.NotificationSounds,
            SettingsDetail.NotificationProfiles,
            SettingsDetail.NotificationDelivery,
            SettingsDetail.DevicePrivacy,
            SettingsDetail.NetworkProxy,
            SettingsDetail.Data,
            SettingsDetail.HelpSupport,
            SettingsDetail.LearnWhiteNoise,
            SettingsDetail.Help,
            SettingsDetail.About,
            SettingsDetail.Licenses,
            SettingsDetail.LicenseNotice,
            SettingsDetail.BugReport,
            SettingsDetail.Donate,
            SettingsDetail.Developer,
            -> true
            SettingsDetail.DiagnosticsImprovements -> runtimeReady
            else -> false
        }

    /** Use the same stable list and control anchors as Settings search. */
    fun searchable(entry: SettingsSearchEntry): Boolean =
        !entry.accountRequired &&
            allows(entry.destination) &&
            allowsItem(entry.itemKey) &&
            allowsRow(entry.itemKey, entry.rowKey)

    fun allowsItem(key: Any?): Boolean =
        when (key) {
            "search.DataUsage.4", "search.DataUsage.5", // Active download queue
            "search.DataUsage.9", "search.DataUsage.10", "search.DataUsage.11", // Profile storage and erasure
            "search.Developer.4", "search.Developer.5", "search.Developer.6", // Demo creates an identity
            "search.Developer.7", "search.Developer.8", // Keys and quarantined groups
            "search.DevicePrivacy.3", "search.DevicePrivacy.4", // Block list
            "search.DevicePrivacy.5", "search.DevicePrivacy.6", // Disappearing messages
            "search.NotificationDelivery.1", "search.NotificationDelivery.2", // Delivery method
            "search.NotificationDelivery.3", "search.NotificationDelivery.4", // Push recovery
            -> false
            "search.DevicePrivacy.7", "search.DevicePrivacy.8" -> runtimeReady
            else -> true
        }

    fun allowsRow(
        item: Any?,
        row: String?,
    ): Boolean =
        when (item) {
            "search.Appearance.2" -> row != "action_color" && row != "chat_bubble_colors"
            "search.Chats.1" -> row != "chat_folders" && row != "custom_emoji"
            "search.Developer.10" -> row != "seed_fixture" && (runtimeReady || row != "diagnostics")
            "search.DevicePrivacy.2" -> row != "wipe_when_unlinked"
            "search.HelpSupport.1" -> row != "chat_with_support"
            "allowed" -> row != "chats" && row != "people"
            else -> true
        }
}
