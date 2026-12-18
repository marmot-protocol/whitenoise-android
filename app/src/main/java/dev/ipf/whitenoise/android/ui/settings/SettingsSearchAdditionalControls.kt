package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.SwipeBinding
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** Contributions from enum-driven controls and small nested destinations. */
@Suppress("LongMethod") // Declarative contributions, including existing enum-owned controls.
internal fun settingsSearchAdditionalControls(): List<SettingsSearchEntry> =
    buildList {
        // Existing stable actions, including toolbar/pinned controls outside SettingsGroup rows.
        val sc = SettingsDetail.ShareConnect
        val scCat = R.string.share_and_connect
        control("ShareConnect.scan_qr_code", R.string.scan_qr_code, scCat, sc, row = "scan_qr_code", account = true)
        control(
            "ShareConnect.share",
            R.string.share_profile,
            scCat,
            sc,
            row = "share_profile",
            account = true,
            extraAliases =
                listOf(
                    R.string.share_profile_url,
                    R.string.share_profile_picture,
                    R.string.share_connect_save_to_gallery,
                ),
        )
        control(
            "ShareConnect.copy_public_key",
            R.string.copy_public_key,
            scCat,
            sc,
            row = "copy_public_key",
            account = true,
        )
        val help = R.string.help
        control(
            "Help.open_bug_report",
            R.string.report_bug_open_github,
            help,
            SettingsDetail.BugReport,
            row = "open_github",
        )
        val kp = SettingsDetail.KeyPackages
        val kpCat = R.string.key_packages
        val kpPub = "search.KeyPackages.publishing"
        control("KeyPackages.refresh", R.string.refresh, kpCat, kp, row = "refresh", account = true)
        control("KeyPackages.republish", R.string.republish, kpCat, kp, kpPub, "republish", account = true)
        control(
            "KeyPackages.publish_new",
            R.string.developer_publish_new,
            kpCat,
            kp,
            kpPub,
            "publish_new",
            account = true,
        )
        control(
            "Support.start_chat",
            R.string.start_chat,
            R.string.support,
            SettingsDetail.Support,
            "search.SupportScreen.5",
            account = true,
        )
        val data = SettingsDetail.Data
        val dataCat = R.string.data_usage_title
        control(
            "Data.low_data_mode",
            R.string.low_data_mode_title,
            dataCat,
            data,
            "search.DataUsage.12",
            "low_data_mode",
            R.string.low_data_mode_subtitle,
        )

        control(
            "Appearance.theme",
            R.string.appearance_theme,
            R.string.appearance,
            SettingsDetail.Appearance,
            "search.Appearance.2",
            "theme",
        )
        control(
            "Dictation.result",
            R.string.dictation_result_title,
            R.string.dictation_settings_title,
            SettingsDetail.Dictation,
            "search.DictationSettings.4",
            "result",
        )
        val priv = SettingsDetail.DevicePrivacy
        val privCat = R.string.settings_privacy_security
        val privItem = "search.DevicePrivacy.2"
        control(
            "Developer.review_demo",
            R.string.review_demo_section,
            R.string.developer_tools,
            SettingsDetail.Developer,
            "search.Developer.5",
            "review_demo",
        )
        control(
            "Privacy.wipe_when_unlinked",
            R.string.wipe_when_unlinked,
            privCat,
            priv,
            privItem,
            "wipe_when_unlinked",
            R.string.wipe_when_unlinked_detail,
        )
        addAppLockControls()

        val nd = SettingsDetail.NotificationDelivery
        val ndCat = R.string.notification_delivery_battery
        val nd2 = "search.NotificationDelivery.2"
        val nd6 = "search.NotificationDelivery.6"
        control(
            "Notifications.push",
            R.string.notification_delivery_push,
            ndCat,
            nd,
            nd2,
            "fcm",
            R.string.notification_delivery_push_detail,
            push = true,
        )
        control(
            "Notifications.local",
            R.string.local_notifications,
            ndCat,
            nd,
            nd2,
            "local",
            R.string.notification_delivery_local_detail,
        )
        val ntf = SettingsDetail.Notifications
        val ntfCat = R.string.notifications
        control(
            "Notifications.previews",
            R.string.notification_show_previews,
            ntfCat,
            ntf,
            "search.Notifications.1",
            "previews",
            R.string.notification_show_previews_detail,
        )
        control(
            "Notifications.profiles",
            R.string.notification_profiles_title,
            ntfCat,
            ntf,
            "search.Notifications.2",
            "profiles",
            R.string.explanation_privacy_notif_profiles,
            aliases = R.string.settings_search_alias_notification_profiles,
        )
        control("Notifications.permission", R.string.notification_permission_status, ndCat, nd, nd6, "permission")
        control("Notifications.battery", R.string.notification_battery_policy, ndCat, nd, nd6, "battery")

        val ns = SettingsDetail.NotificationSounds
        val nsCat = R.string.notification_sounds_vibration
        control(
            "Notifications.sound",
            R.string.notification_tones,
            nsCat,
            ns,
            "search.NotificationSounds.5",
            aliases = R.string.settings_search_alias_sound,
        )
        control(
            "Notifications.spoken_audio",
            R.string.notification_quiet_during_spoken_audio,
            nsCat,
            ns,
            "search.NotificationSounds.7",
            "spoken-audio",
            R.string.notification_quiet_during_spoken_audio_detail,
        )
        control(
            "Notifications.categories",
            R.string.notification_categories,
            nsCat,
            ns,
            "search.NotificationSounds.2",
            summary = R.string.notification_categories_detail,
        )

        MediaAutoDownloadType.entries.forEach { type ->
            control(
                "Data.download.${type.name}",
                type.labelRes,
                R.string.download_automatic,
                data,
                "search.DataUsage.2",
                type.preferenceKey,
                R.string.download_rules_help,
            )
        }
        control(
            "Data.queue",
            R.string.download_queue,
            R.string.settings_data_usage,
            data,
            "search.DataUsage.5",
            "queue",
        )
        addGestureAndHeaderControls()
        addTranslationAndHistoryControls()
        addAgentsAndKeysControls()
        addAboutAndSupportControls()
        addRelayControls()
        addAccountHomeControls()
    }

/**
 * Adds one searchable control entry, with account- and push-only controls flagged so search hides them when
 * unavailable.
 */
@Suppress("LongParameterList") // Named catalog fields mirror the typed entry.
private fun MutableList<SettingsSearchEntry>.control(
    id: String,
    title: Int,
    category: Int,
    destination: SettingsDetail?,
    item: String? = null,
    row: String? = null,
    summary: Int? = null,
    account: Boolean = false,
    push: Boolean = false,
    aliases: Int? = null,
    extraAliases: List<Int> = emptyList(),
) {
    add(
        SettingsSearchEntry(
            id = id,
            titleRes = title,
            categoryRes = category,
            destination = destination,
            itemKey = item,
            rowKey = row,
            summaryRes = summary,
            aliasesRes = aliases,
            accountRequired = account,
            pushRequired = push,
            additionalAliasLabelRes = extraAliases,
        ),
    )
}

/** Adds the swipe gesture, pull-to-unread, flip-to-QR, chat header and gesture reset controls. */
private fun MutableList<SettingsSearchEntry>.addGestureAndHeaderControls() {
    val gest = SettingsDetail.Gestures
    val gestCat = R.string.gestures_title
    SwipeBinding.entries.forEach { binding ->
        val messages = binding == SwipeBinding.MessageLeft || binding == SwipeBinding.MessageRight
        val left = binding == SwipeBinding.MessageLeft || binding == SwipeBinding.ChatLeft
        control(
            "Gestures.${binding.name}",
            if (left) R.string.gestures_left else R.string.gestures_right,
            if (messages) R.string.gestures_messages else R.string.chats,
            gest,
            if (messages) "search.GestureSettings.2" else "search.GestureSettings.4",
            binding.name,
        )
    }
    control(
        "Gestures.pull_unread",
        R.string.pull_unread_setting,
        gestCat,
        gest,
        "search.GestureSettings.5",
        "pull_unread",
    )
    control(
        "Gestures.flip_to_show_qr",
        R.string.flip_to_show_qr_setting,
        gestCat,
        gest,
        "search.GestureSettings.5",
        "flip_to_show_qr",
    )
    HeaderShortcut.entries.map(::headerShortcutRow).forEach { row ->
        control(
            "ChatHeader.${row.key}",
            row.titleRes,
            R.string.header_shortcuts_title,
            SettingsDetail.ChatHeader,
            "search.ChatHeaderSettings.1",
            row.key,
        )
    }
    control("Gestures.reset", R.string.reset_to_default, gestCat, gest, "search.GestureSettings.7", "reset")
}

/** Adds the translation, About and bug report links, and History backups controls. */
private fun MutableList<SettingsSearchEntry>.addTranslationAndHistoryControls() {
    val help = R.string.help
    val dataCat = R.string.data_usage_title
    val tr = SettingsDetail.Translation
    val trCat = R.string.translation_title
    control(
        "Translation.automatic",
        R.string.translation_automatic,
        trCat,
        tr,
        "search.TranslationSettings.1",
        "automatic",
    )
    control(
        "Translation.target",
        R.string.translation_target_language,
        trCat,
        tr,
        "search.TranslationSettings.1",
        "target",
    )
    control("Help.about", R.string.about, help, SettingsDetail.About)
    control("Help.bug_report", R.string.report_a_bug, help, SettingsDetail.BugReport)
    val hb = SettingsDetail.HistoryBackups
    control(
        "home.HistoryBackups",
        R.string.history_backups,
        dataCat,
        hb,
        summary = R.string.explanation_organize_hub_history_backups,
        account = true,
    )
    control(
        "HistoryBackups.restore",
        R.string.history_backups_restore,
        R.string.history_backups,
        hb,
        "search.HistoryBackups.4",
        account = true,
    )
}

/** Adds the AI agent setup and review controls and the profile public and private key controls. */
private fun MutableList<SettingsSearchEntry>.addAgentsAndKeysControls() {
    // The AI agents screen's setup prompt and agent key review.
    val ai = SettingsDetail.AiAgents
    control(
        "AiAgents.setup_prompt",
        R.string.ai_agents_copy_setup_prompt,
        R.string.ai_agents,
        ai,
        "search.AiAgents.4",
        account = true,
    )
    control(
        "AiAgents.review_agent_key",
        R.string.ai_agent_review_key,
        R.string.ai_agents,
        ai,
        "search.AiAgents.7",
        "review_agent_key",
        account = true,
    )

    val keys = SettingsDetail.AccountKeys
    val keysCat = R.string.settings_profile_keys
    control(
        "Account.public_key",
        R.string.public_key,
        keysCat,
        keys,
        "search.AccountKeys.4",
        "public_key",
        account = true,
    )
    control(
        "Account.private_key",
        R.string.private_key,
        keysCat,
        keys,
        "search.AccountKeys.8",
        "private_key",
        account = true,
    )
}

/** Adds the About page links, Share & connect, the support relays page and chat folder creation. */
private fun MutableList<SettingsSearchEntry>.addAboutAndSupportControls() {
    val about = SettingsDetail.About
    val aboutCat = R.string.about_and_licenses
    val aboutItem = "search.HelpAboutScreens.11"
    control(
        "About.licenses",
        R.string.open_source_licenses,
        aboutCat,
        about,
        aboutItem,
        "licenses",
        R.string.open_source_licenses_subtitle,
    )
    control(
        "About.privacy",
        R.string.privacy_policy,
        aboutCat,
        about,
        aboutItem,
        "privacy",
        R.string.privacy_policy_subtitle,
    )
    control(
        "Account.share_connect",
        R.string.share_and_connect,
        R.string.account,
        SettingsDetail.ShareConnect,
        account = true,
    )
    control(
        "Support.relays",
        R.string.support_open_relays,
        R.string.chat_with_support,
        SettingsDetail.SupportRelays,
        account = true,
    )
    control(
        "ChatFolders.create",
        R.string.folder_new_title,
        R.string.chat_folders_title,
        SettingsDetail.ChatFolders,
        row = "create",
        account = true,
    )
}

/** Adds the posting, receiving, add and restore relay controls. */
private fun MutableList<SettingsSearchEntry>.addRelayControls() {
    val relays = SettingsDetail.Relays
    control(
        "Relays.posting",
        R.string.nip_65,
        R.string.relays,
        relays,
        "search.Relays.3",
        "posting",
        account = true,
    )
    control(
        "Relays.receiving",
        R.string.inbox,
        R.string.relays,
        relays,
        "search.Relays.3",
        "receiving",
        account = true,
    )
    control("Relays.add", R.string.add_relay, R.string.relays, relays, "search.Relays.6", "add", account = true)
    control(
        "Relays.restore",
        R.string.restore_default_relays,
        R.string.relays,
        relays,
        "search.Relays.8",
        account = true,
    )
}

/** Adds the settings home account controls: sign out, erase data, add or switch profile, and app updates. */
private fun MutableList<SettingsSearchEntry>.addAccountHomeControls() {
    val data = SettingsDetail.Data
    val dataCat = R.string.data_usage_title
    control("Home.sign_out", R.string.sign_out, R.string.account, null, "SignOut", account = true)
    control(
        "Data.erase_all_app_data",
        R.string.erase_all_app_data,
        dataCat,
        data,
        "search.DataUsage.11",
        "erase_all_app_data",
        R.string.erase_all_app_data_detail,
        account = true,
    )
    control(
        "Home.add_profile",
        R.string.add_profile,
        R.string.account,
        null,
        "Profile",
        "add_profile",
        account = true,
    )
    control(
        "Home.switch_profile",
        R.string.switch_profile,
        R.string.account,
        null,
        "Profile",
        "switch_profile",
        account = true,
    )
    control("Home.update_available", R.string.app_updates, R.string.settings, null, "AppUpdateAvailable")
    control("Home.update_controls", R.string.app_updates, R.string.settings, null, "AppUpdateControls")
}

private fun MutableList<SettingsSearchEntry>.addAppLockControls() {
    val appLock = SettingsDetail.AppLock
    val appLockCat = R.string.require_app_unlock
    control(
        "Privacy.security_settings",
        R.string.open_android_security_settings,
        appLockCat,
        appLock,
        "search.AppLock.2",
        "security_settings",
    )
    control("Privacy.auto_lock", R.string.auto_lock, appLockCat, appLock, "search.AppLock.6", "auto_lock")
    control(
        "AppLock.change_passcode",
        R.string.app_lock_change_passcode,
        appLockCat,
        appLock,
        "search.AppLock.4",
        "change_passcode",
        R.string.app_lock_change_passcode_detail,
    )
    control(
        "AppLock.biometric_shortcut",
        R.string.app_lock_biometric_shortcut,
        appLockCat,
        appLock,
        "search.AppLock.4",
        "biometric_shortcut",
        R.string.app_lock_biometric_shortcut_detail,
    )
}
