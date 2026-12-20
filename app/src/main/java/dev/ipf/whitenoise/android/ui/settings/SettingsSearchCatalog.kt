package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** UI-owned, resource-backed metadata. Dynamic rows and private values are deliberately absent. */
internal fun settingsSearchCatalog(): List<SettingsSearchEntry> =
    buildList {
        SettingsHomeRow.entries.forEach { row ->
            add(
                SettingsSearchEntry(
                    id = "home.${row.name}",
                    titleRes = row.titleRes,
                    categoryRes = row.section.searchCategoryRes ?: R.string.settings,
                    destination = row.detail,
                    accountRequired = row.section == SettingsHomeSection.Profile,
                ),
            )
        }
        addAll(accountAndChatsHubEntries())
        addAll(voiceHelpAndNotificationHubEntries())
        addAll(voiceNoteSettingsSearchEntries())
        addAll(appearanceAndStorageSearchEntries())
        addAll(privacySearchEntries())
        addAll(speechSearchEntries())
        addAll(diagnosticsAndDeveloperSearchEntries())
        addAll(accountAndCustomizationSearchEntries())
        addAll(settingsSearchAdditionalControls())
        addAll(chatDefaultsSearchEntries())
    }

internal fun hubEntry(
    id: String,
    title: Int,
    category: Int,
    destination: SettingsDetail,
    item: String? = null,
    row: String? = null,
    summary: Int? = null,
    alias: Int? = null,
    account: Boolean = false,
) = SettingsSearchEntry(
    id,
    title,
    category,
    destination,
    itemKey = item,
    rowKey = row,
    summaryRes = summary,
    aliasesRes = alias,
    accountRequired = account,
)

private data class CatalogRow(
    val idSuffix: String,
    @param:StringRes val titleRes: Int,
    val item: String,
    val rowKey: String = idSuffix,
    @param:StringRes val summaryRes: Int? = null,
    @param:StringRes val aliasesRes: Int? = null,
    val developerRequired: Boolean = false,
    val nonAmoledRequired: Boolean = false,
)

private class CatalogSection(
    private val prefix: String,
    @param:StringRes private val categoryRes: Int,
    private val destination: SettingsDetail,
    private val itemPrefix: String = "search.$prefix.",
    private val accountRequired: Boolean = false,
) {
    fun entries(vararg rows: CatalogRow): List<SettingsSearchEntry> =
        rows.map { row ->
            SettingsSearchEntry(
                id = "$prefix.${row.idSuffix}",
                titleRes = row.titleRes,
                categoryRes = categoryRes,
                destination = destination,
                itemKey = "$itemPrefix${row.item}",
                rowKey = row.rowKey,
                summaryRes = row.summaryRes,
                aliasesRes = row.aliasesRes,
                accountRequired = accountRequired,
                developerRequired = row.developerRequired,
                nonAmoledRequired = row.nonAmoledRequired,
            )
        }
}

/** Destinations and controls reached through the intermediate Account and Chats hub pages. */
private fun accountAndChatsHubEntries(): List<SettingsSearchEntry> =
    listOf(
        hubEntry("home.Profile", R.string.profile, R.string.account, SettingsDetail.Profile, account = true),
        hubEntry(
            "home.ProfileKeys",
            R.string.settings_profile_keys,
            R.string.account,
            SettingsDetail.AccountKeys,
            account = true,
        ),
        hubEntry("home.Relays", R.string.relays, R.string.account, SettingsDetail.Relays, account = true),
        hubEntry("home.ChatFolders", R.string.chat_folders_title, R.string.chats, SettingsDetail.ChatFolders),
        hubEntry(
            "home.Gestures",
            R.string.gestures_title,
            R.string.chats,
            SettingsDetail.Gestures,
            alias = R.string.settings_search_alias_gestures,
        ),
        hubEntry("home.ChatHeader", R.string.header_shortcuts_title, R.string.chats, SettingsDetail.ChatHeader),
    ) +
        CatalogSection("Chats", R.string.chats, SettingsDetail.Chats).entries(
            CatalogRow("composer", R.string.composer_settings, "1", summaryRes = R.string.composer_settings_detail),
            CatalogRow("enter_behavior", R.string.enter_key_behavior_title, "1"),
            CatalogRow(
                "quick_reactions",
                R.string.quick_reactions,
                "1",
                summaryRes = R.string.configure_reactions_guidance,
            ),
            CatalogRow("custom_emoji", R.string.custom_emoji, "1"),
            CatalogRow(
                "wide_group_messages",
                R.string.wide_group_messages,
                "1",
                summaryRes = R.string.wide_group_messages_subtitle,
                aliasesRes = R.string.settings_search_alias_wide_group_messages,
            ),
            CatalogRow(
                "collapse_long_messages",
                R.string.collapse_long_messages,
                "1",
                summaryRes = R.string.collapse_long_messages_subtitle,
                aliasesRes = R.string.settings_search_alias_collapse_long_messages,
            ),
            CatalogRow(
                "quick_account_switching",
                R.string.quick_account_switching,
                "1",
                summaryRes = R.string.quick_account_switching_detail,
            ),
        )

/** Destinations and controls reached through Voice & language, Help & support, Notifications and Account devices. */
private fun voiceHelpAndNotificationHubEntries(): List<SettingsSearchEntry> {
    val voice = R.string.settings_voice_language
    val help = R.string.settings_help_support
    return listOf(
        hubEntry(
            "VoiceLanguage.language",
            R.string.language,
            voice,
            SettingsDetail.VoiceLanguage,
            "search.VoiceLanguage.1",
            "language",
        ),
        hubEntry(
            "home.ReadAloud",
            R.string.settings_read_aloud,
            voice,
            SettingsDetail.TextToSpeech,
            alias = R.string.settings_search_alias_read_aloud,
        ),
        hubEntry("home.Dictation", R.string.dictation_settings_title, voice, SettingsDetail.Dictation),
        hubEntry("home.Translation", R.string.translation_title, voice, SettingsDetail.Translation),
        hubEntry("home.Help", R.string.help, help, SettingsDetail.Help),
        hubEntry("home.ChatWithSupport", R.string.chat_with_support, help, SettingsDetail.Support, account = true),
        hubEntry("home.Donate", R.string.settings_donate, help, SettingsDetail.Donate),
        hubEntry("home.DeveloperTools", R.string.developer_tools, help, SettingsDetail.Developer),
        hubEntry(
            "home.NotificationSounds",
            R.string.notification_sounds_vibration,
            R.string.notifications,
            SettingsDetail.NotificationSounds,
        ),
        hubEntry(
            "home.NotificationDelivery",
            R.string.notification_delivery_battery,
            R.string.notifications,
            SettingsDetail.NotificationDelivery,
        ),
        hubEntry(
            "Account.linked_devices",
            R.string.linked_devices,
            R.string.account,
            SettingsDetail.Account,
            "search.Account.1",
            "linked_devices",
            alias = R.string.settings_search_alias_linked_devices,
            account = true,
        ),
        hubEntry("home.LearnWhiteNoise", R.string.learn_white_noise, help, SettingsDetail.LearnWhiteNoise),
    )
}

private fun appearanceAndStorageSearchEntries(): List<SettingsSearchEntry> =
    CatalogSection("Appearance", R.string.appearance, SettingsDetail.Appearance).entries(
        CatalogRow("action_color", R.string.action_color, "2", nonAmoledRequired = true),
        CatalogRow("chat_bubble_colors", R.string.chat_bubble_colors, "2"),
        CatalogRow("font_family", R.string.app_font, "4"),
        CatalogRow("font_size", R.string.font_size, "4", aliasesRes = R.string.settings_search_alias_font_size),
        CatalogRow(
            "date_time_format",
            R.string.date_time_format,
            "4",
            aliasesRes = R.string.settings_search_alias_date_time_format,
        ),
    ) +
        DATA_USAGE_SEARCH_SECTION.entries(
            CatalogRow(
                "manage_storage",
                R.string.manage_storage_title,
                "10",
                summaryRes = R.string.manage_storage_entry_subtitle,
            ),
        ) +
        CatalogSection("ManageStorage", R.string.manage_storage_title, SettingsDetail.ManageStorage).entries(
            CatalogRow("largest", R.string.storage_largest_attachments, "3"),
            CatalogRow("older", R.string.storage_remove_older, "3"),
            CatalogRow("cache", R.string.storage_clear_cache, "3", summaryRes = R.string.storage_clear_cache_subtitle),
            CatalogRow(
                "keep_media",
                R.string.storage_keep_media,
                "6",
                rowKey = "keep",
                summaryRes = R.string.storage_keep_media_help,
            ),
            CatalogRow(
                "document_destination",
                R.string.storage_document_destination_title,
                "7",
                rowKey = "document_destination",
                summaryRes = R.string.storage_document_destination_ask_subtitle,
            ),
        ) +
        dataUsageTrailingSearchEntries()

private val DATA_USAGE_SEARCH_SECTION =
    CatalogSection(
        prefix = "Data",
        categoryRes = R.string.settings_data_usage,
        destination = SettingsDetail.Data,
        itemPrefix = "search.DataUsage.",
    )

private fun dataUsageTrailingSearchEntries(): List<SettingsSearchEntry> =
    DATA_USAGE_SEARCH_SECTION.entries(
        CatalogRow("reset", R.string.download_reset, "2", summaryRes = R.string.download_reset_help),
        CatalogRow("trusted_audience", R.string.download_sender_audience, "13"),
        CatalogRow("manage_trusted_people", R.string.download_manage_trusted_people, "13"),
        CatalogRow("quality", R.string.download_quality, "7"),
        CatalogRow(
            "public_jpeg_previews",
            R.string.public_jpeg_previews_title,
            "9",
            summaryRes = R.string.public_jpeg_previews_privacy,
        ),
        CatalogRow(
            "remote_giphy_auto_load",
            R.string.remote_giphy_auto_load_title,
            "9",
            summaryRes = R.string.remote_giphy_auto_load_privacy,
        ),
    )

private fun privacySearchEntries(): List<SettingsSearchEntry> =
    CatalogSection("DevicePrivacy", R.string.settings_privacy_security, SettingsDetail.DevicePrivacy).entries(
        CatalogRow(
            "screen_security",
            R.string.allow_chat_screenshots,
            "2",
            summaryRes = R.string.allow_chat_screenshots_subtitle,
        ),
        CatalogRow(
            "incognito_keyboard",
            R.string.force_incognito_keyboard,
            "2",
            summaryRes = R.string.incognito_keyboard_detail,
        ),
        CatalogRow("ask_before_opening_files", R.string.ask_before_opening_files, "2"),
        CatalogRow(
            "device_authentication",
            R.string.require_app_unlock,
            "2",
            summaryRes = R.string.explanation_privacy_app_lock,
        ),
        CatalogRow("blocked_users", R.string.blocked_users, "4"),
        CatalogRow(
            "default_disappearing_messages",
            R.string.default_disappearing_messages,
            "6",
            summaryRes = R.string.default_disappearing_messages_detail,
        ),
        CatalogRow("diagnostics", R.string.diagnostics_improvements, "8"),
    ) +
        CatalogSection("AppLock", R.string.require_app_unlock, SettingsDetail.AppLock).entries(
            CatalogRow(
                "method_off",
                R.string.app_lock_method_off,
                "2",
                summaryRes = R.string.app_lock_method_off_detail,
            ),
            CatalogRow(
                "method_device",
                R.string.app_lock_method_device,
                "2",
                summaryRes = R.string.app_lock_method_device_detail,
            ),
            CatalogRow(
                "method_passcode",
                R.string.app_lock_method_passcode,
                "2",
                summaryRes = R.string.app_lock_method_passcode_detail,
            ),
        )

private fun speechSearchEntries(): List<SettingsSearchEntry> =
    CatalogSection("TextToSpeech", R.string.settings_read_aloud, SettingsDetail.TextToSpeech).entries(
        CatalogRow("engine", R.string.tts_settings_engine_title, "1"),
        CatalogRow("voice", R.string.tts_voice_title, "1"),
        CatalogRow("rate", R.string.tts_settings_rate_title, "1"),
        CatalogRow(
            "auto_read",
            R.string.tts_auto_read_default_global_title,
            "3",
            summaryRes = R.string.tts_auto_read_default_global_subtitle,
            aliasesRes = R.string.settings_search_alias_tts_auto_read,
        ),
        CatalogRow(
            "media_mix",
            R.string.tts_media_mix_title,
            "3",
            summaryRes = R.string.tts_media_mix_subtitle,
        ),
        CatalogRow("mix_volume", R.string.tts_media_mix_volume_title, "3"),
        CatalogRow("refresh", R.string.refresh, "4"),
        CatalogRow("android_settings", R.string.speech_android_settings, "4"),
    ) +
        CatalogSection(
            "Dictation",
            R.string.dictation_settings_title,
            SettingsDetail.Dictation,
            itemPrefix = "search.DictationSettings.",
        ).entries(
            CatalogRow("provider", R.string.dictation_provider_title, "4"),
            CatalogRow(
                "pause_other_audio",
                R.string.dictation_pause_other_audio_title,
                "4",
                summaryRes = R.string.dictation_pause_other_audio_subtitle,
            ),
            CatalogRow("finish", R.string.dictation_finish_title, "4"),
            CatalogRow("android_settings", R.string.speech_android_settings, "6"),
        )

private fun diagnosticsAndDeveloperSearchEntries(): List<SettingsSearchEntry> =
    CatalogSection(
        "DiagnosticsImprovements",
        R.string.diagnostics_improvements,
        SettingsDetail.DiagnosticsImprovements,
    ).entries(
        CatalogRow("usage", R.string.usage_diagnostics_title, "1", summaryRes = R.string.usage_diagnostics_subtitle),
        CatalogRow("audit_logs", R.string.audit_upload_title, "1", summaryRes = R.string.audit_upload_subtitle),
        CatalogRow("delivery", R.string.audit_delivery_title, "delivery", rowKey = "audit_delivery_status"),
        CatalogRow("retention", R.string.audit_retention_title, "4", rowKey = "audit_retention"),
        CatalogRow(
            "choose_audit_files",
            R.string.choose_audit_files,
            "4",
            rowKey = "select_audit_files",
            summaryRes = R.string.choose_audit_files_subtitle,
        ),
        CatalogRow("export", R.string.export_audit_logs, "4", summaryRes = R.string.export_audit_logs_subtitle),
        CatalogRow("delete", R.string.delete_audit_logs, "4", summaryRes = R.string.diagnostics_storage_device),
    ) +
        CatalogSection("Developer", R.string.developer_tools, SettingsDetail.Developer).entries(
            CatalogRow("developer_mode", R.string.developer_mode, "2"),
            CatalogRow(
                "key_packages",
                R.string.key_packages,
                "7",
                summaryRes = R.string.key_packages_settings_subtitle,
            ),
            CatalogRow("quarantined_groups", R.string.quarantined_groups, "8", developerRequired = true),
            CatalogRow("streaming_debug", R.string.streaming_debug, "10", developerRequired = true),
            CatalogRow(
                "diagnostics",
                R.string.diagnostics,
                "10",
                summaryRes = R.string.diagnostics_settings_subtitle,
                developerRequired = true,
            ),
        )

private fun accountAndCustomizationSearchEntries(): List<SettingsSearchEntry> =
    CatalogSection("AiAgents", R.string.ai_agents, SettingsDetail.AiAgents, accountRequired = true).entries(
        CatalogRow("public_key", R.string.copy_public_key, "5"),
        CatalogRow("docs", R.string.ai_agents_setup_guide, "7"),
    ) +
        CatalogSection(
            "ChatFolders",
            R.string.chat_folders_title,
            SettingsDetail.ChatFolders,
            accountRequired = true,
        ).entries(
            CatalogRow("restore", R.string.folder_restore_defaults, "2"),
        ) +
        hubEntry(
            "CustomEmoji.emoji_sets",
            R.string.emoji_sets_title,
            R.string.custom_emoji,
            SettingsDetail.EmojiSets,
            account = true,
        ) +
        CatalogSection("CustomEmoji", R.string.custom_emoji, SettingsDetail.CustomEmoji).entries(
            CatalogRow("choose_photo", R.string.choose_photos, "2"),
            CatalogRow("choose_file", R.string.choose_files, "2"),
        ) +
        CatalogSection(
            "AccountKeys",
            R.string.settings_profile_keys,
            SettingsDetail.AccountKeys,
            accountRequired = true,
        ).entries(
            CatalogRow("copy_private_key", R.string.copy_private_key, "8"),
            CatalogRow("export_encrypted", R.string.export_encrypted_private_key, "11"),
            CatalogRow("export_raw", R.string.export_nsec, "11"),
            CatalogRow("sign_out", R.string.sign_out, "13"),
            CatalogRow("wipe", R.string.sign_out_and_wipe, "14"),
        )
