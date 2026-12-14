package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** The tour's chapters, in reading order. Each topic belongs to exactly one. */
internal enum class LearnChapter(
    @param:StringRes val title: Int,
) {
    Basics(R.string.learn_chapter_basics),
    Messaging(R.string.learn_chapter_messaging),
    VoiceLanguage(R.string.learn_chapter_voice_language),
    Organize(R.string.learn_chapter_organize),
    Media(R.string.learn_chapter_media),
    Privacy(R.string.learn_chapter_privacy),
    Profiles(R.string.learn_chapter_profiles),
    Personalize(R.string.learn_chapter_personalize),
    Beyond(R.string.learn_chapter_beyond),
}

/**
 * One page of the tour. Declaration order is reading order, and a chapter's topics stay together.
 * [artwork] replaces the [icon] badge on the page; [setting] is the Settings page that controls the topic.
 */
internal enum class LearnTopic(
    val chapter: LearnChapter,
    @param:StringRes val title: Int,
    @param:StringRes val body: Int,
    @param:DrawableRes val icon: Int,
    @param:DrawableRes val artwork: Int? = null,
    @param:StringRes val firstRunBody: Int = body,
    val setting: SettingsDetail? = null,
) {
    Welcome(
        LearnChapter.Basics,
        R.string.first_run_learn_title,
        R.string.first_run_learn_intro,
        R.drawable.ic_white_noise_mark,
        artwork = R.drawable.ic_white_noise_mark,
    ),
    Invite(
        LearnChapter.Basics,
        R.string.learn_share_title,
        R.string.learn_share_body,
        R.drawable.ic_settings_qr_code_2,
        artwork = R.drawable.learn_share,
        firstRunBody = R.string.first_run_learn_share,
    ),
    Connect(
        LearnChapter.Basics,
        R.string.learn_find_title,
        R.string.learn_find_body,
        R.drawable.ic_qr_code_scanner,
        artwork = R.drawable.learn_connect,
        firstRunBody = R.string.first_run_learn_find,
    ),
    Groups(
        LearnChapter.Basics,
        R.string.learn_group_title,
        R.string.learn_group_body,
        R.drawable.ic_group_add,
        artwork = R.drawable.learn_groups,
        firstRunBody = R.string.first_run_learn_groups,
    ),
    Actions(
        LearnChapter.Basics,
        R.string.learn_actions_title,
        R.string.learn_actions_body,
        R.drawable.ic_reply,
        artwork = R.drawable.learn_actions,
        firstRunBody = R.string.first_run_learn_actions,
        setting = SettingsDetail.Gestures,
    ),
    EditDelete(
        LearnChapter.Messaging,
        R.string.learn_edit_title,
        R.string.learn_edit_body,
        R.drawable.ic_edit,
    ),
    Forward(
        LearnChapter.Messaging,
        R.string.learn_forward_title,
        R.string.learn_forward_body,
        R.drawable.ic_forward,
    ),
    Select(
        LearnChapter.Messaging,
        R.string.learn_select_title,
        R.string.learn_select_body,
        R.drawable.ic_select_all,
    ),
    Attach(
        LearnChapter.Messaging,
        R.string.learn_attach_title,
        R.string.learn_attach_body,
        R.drawable.ic_add,
    ),
    Polls(
        LearnChapter.Messaging,
        R.string.learn_polls_title,
        R.string.learn_polls_body,
        R.drawable.ic_playlist_add_check,
    ),
    Mentions(
        LearnChapter.Messaging,
        R.string.learn_mentions_title,
        R.string.learn_mentions_body,
        R.drawable.ic_alternate_email,
    ),
    KeepOnScreen(
        LearnChapter.Messaging,
        R.string.learn_keep_title,
        R.string.learn_keep_body,
        R.drawable.ic_floating_message,
    ),
    SearchChat(
        LearnChapter.Messaging,
        R.string.learn_search_chat_title,
        R.string.learn_search_chat_body,
        R.drawable.ic_search,
    ),
    Disappearing(
        LearnChapter.Messaging,
        R.string.learn_disappearing_title,
        R.string.learn_disappearing_body,
        R.drawable.ic_timer,
        setting = SettingsDetail.DevicePrivacy,
    ),
    VoiceMessages(
        LearnChapter.VoiceLanguage,
        R.string.learn_voice_title,
        R.string.learn_voice_body,
        R.drawable.ic_voice_note,
        setting = SettingsDetail.VoiceNotes,
    ),
    Transcribe(
        LearnChapter.VoiceLanguage,
        R.string.learn_transcribe_title,
        R.string.learn_transcribe_body,
        R.drawable.ic_text_fields,
        setting = SettingsDetail.VoiceNotes,
    ),
    Dictation(
        LearnChapter.VoiceLanguage,
        R.string.learn_dictation_title,
        R.string.learn_dictation_body,
        R.drawable.ic_mic,
        setting = SettingsDetail.Dictation,
    ),
    ReadAloud(
        LearnChapter.VoiceLanguage,
        R.string.learn_read_aloud_title,
        R.string.learn_read_aloud_body,
        R.drawable.ic_text_to_speech,
        setting = SettingsDetail.TextToSpeech,
    ),
    Translate(
        LearnChapter.VoiceLanguage,
        R.string.learn_translate_title,
        R.string.learn_translate_body,
        R.drawable.ic_translate,
        setting = SettingsDetail.Translation,
    ),
    TranslateDraft(
        LearnChapter.VoiceLanguage,
        R.string.learn_translate_draft_title,
        R.string.learn_translate_draft_body,
        R.drawable.ic_keyboard,
    ),
    Language(
        LearnChapter.VoiceLanguage,
        R.string.learn_language_title,
        R.string.learn_language_body,
        R.drawable.ic_language,
        setting = SettingsDetail.Language,
    ),
    Folders(
        LearnChapter.Organize,
        R.string.learn_folders_title,
        R.string.learn_folders_body,
        R.drawable.ic_folder,
        setting = SettingsDetail.ChatFolders,
    ),
    PinMuteArchive(
        LearnChapter.Organize,
        R.string.learn_pin_mute_title,
        R.string.learn_pin_mute_body,
        R.drawable.ic_push_pin,
        setting = SettingsDetail.Gestures,
    ),
    SearchAll(
        LearnChapter.Organize,
        R.string.learn_search_all_title,
        R.string.learn_search_all_body,
        R.drawable.ic_filter_list,
    ),
    HomeShortcut(
        LearnChapter.Organize,
        R.string.learn_shortcut_title,
        R.string.learn_shortcut_body,
        R.drawable.ic_add_to_home_screen,
    ),
    PhotoEditor(
        LearnChapter.Media,
        R.string.learn_photo_editor_title,
        R.string.learn_photo_editor_body,
        R.drawable.ic_editor_crop,
    ),
    SharedMedia(
        LearnChapter.Media,
        R.string.learn_shared_media_title,
        R.string.learn_shared_media_body,
        R.drawable.ic_imagesmode,
    ),
    DataStorage(
        LearnChapter.Media,
        R.string.learn_data_title,
        R.string.learn_data_body,
        R.drawable.ic_settings_hard_drive,
        setting = SettingsDetail.Data,
    ),
    KeyBackup(
        LearnChapter.Privacy,
        R.string.learn_key_backup_title,
        R.string.learn_key_backup_body,
        R.drawable.ic_settings_key,
        setting = SettingsDetail.AccountKeys,
    ),
    AppLock(
        LearnChapter.Privacy,
        R.string.learn_app_lock_title,
        R.string.learn_app_lock_body,
        R.drawable.ic_lock,
        setting = SettingsDetail.DevicePrivacy,
    ),
    NotificationPreviews(
        LearnChapter.Privacy,
        R.string.learn_previews_title,
        R.string.learn_previews_body,
        R.drawable.ic_visibility_off,
        setting = SettingsDetail.Notifications,
    ),
    Block(
        LearnChapter.Privacy,
        R.string.learn_block_title,
        R.string.learn_block_body,
        R.drawable.ic_block,
        setting = SettingsDetail.BlockedUsers,
    ),
    Report(
        LearnChapter.Privacy,
        R.string.learn_report_title,
        R.string.learn_report_body,
        R.drawable.ic_gpp_maybe,
    ),
    Profile(
        LearnChapter.Profiles,
        R.string.learn_profile_title,
        R.string.learn_profile_body,
        R.drawable.ic_person,
        setting = SettingsDetail.Profile,
    ),
    MoreProfiles(
        LearnChapter.Profiles,
        R.string.learn_profiles_title,
        R.string.learn_profiles_body,
        R.drawable.ic_switch_account,
    ),
    Signer(
        LearnChapter.Profiles,
        R.string.learn_signer_title,
        R.string.learn_signer_body,
        R.drawable.ic_admin_panel_settings,
    ),
    Devices(
        LearnChapter.Profiles,
        R.string.learn_devices_title,
        R.string.learn_devices_body,
        R.drawable.ic_devices,
        setting = SettingsDetail.LinkedDevices,
    ),
    HistoryBackup(
        LearnChapter.Profiles,
        R.string.learn_history_title,
        R.string.learn_history_body,
        R.drawable.ic_settings_backup_restore,
        setting = SettingsDetail.HistoryBackups,
    ),
    Appearance(
        LearnChapter.Personalize,
        R.string.learn_appearance_title,
        R.string.learn_appearance_body,
        R.drawable.ic_palette,
        setting = SettingsDetail.Appearance,
    ),
    Swipes(
        LearnChapter.Personalize,
        R.string.learn_swipes_title,
        R.string.learn_swipes_body,
        R.drawable.ic_swipe,
        setting = SettingsDetail.Gestures,
    ),
    Notifications(
        LearnChapter.Personalize,
        R.string.learn_notifications_title,
        R.string.learn_notifications_body,
        R.drawable.ic_notifications_active,
        setting = SettingsDetail.Notifications,
    ),
    Toolbar(
        LearnChapter.Personalize,
        R.string.learn_toolbar_title,
        R.string.learn_toolbar_body,
        R.drawable.ic_tune,
        setting = SettingsDetail.Chats,
    ),
    CustomEmoji(
        LearnChapter.Personalize,
        R.string.learn_emoji_title,
        R.string.learn_emoji_body,
        R.drawable.ic_mood,
        setting = SettingsDetail.CustomEmoji,
    ),
    AiAgents(
        LearnChapter.Beyond,
        R.string.learn_agents_title,
        R.string.learn_agents_body,
        R.drawable.ic_ai_agents,
        setting = SettingsDetail.AiAgents,
    ),
    Relays(
        LearnChapter.Beyond,
        R.string.learn_relays_title,
        R.string.learn_relays_body,
        R.drawable.ic_dns,
        setting = SettingsDetail.Relays,
    ),
    Help(
        LearnChapter.Beyond,
        R.string.learn_help_title,
        R.string.learn_help_body,
        R.drawable.ic_help,
        setting = SettingsDetail.HelpSupport,
    ),
    Interop(
        LearnChapter.Beyond,
        R.string.learn_marmot_title,
        R.string.learn_marmot_body,
        R.drawable.ic_forum,
        artwork = R.drawable.learn_marmot,
    ),
}

/** Topics in reading order: chapter order first, then declaration order within a chapter. */
internal fun learnTopics(firstRun: Boolean): List<LearnTopic> =
    LearnTopic.entries
        .filter { firstRun || it != LearnTopic.Welcome }
        .sortedBy { it.chapter.ordinal }
