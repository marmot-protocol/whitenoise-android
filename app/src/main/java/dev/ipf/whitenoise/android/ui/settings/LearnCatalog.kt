package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.translation.OFFLINE_TRANSLATOR_ZAPSTORE_URL
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/**
 * One line on a tour screen: a feature icon and a sentence whose key words are marked with `<b>`. A row with a
 * [setting] opens it where that page is available, a row with a [url] opens the page in a browser, and a [practice]
 * row opens the practice chat. A [swipeToReply] sentence starts with its `%1$s` placeholder, filled with the swipe
 * that replies in the current layout direction.
 */
internal data class LearnRow(
    @param:DrawableRes val icon: Int,
    @param:StringRes val text: Int,
    val setting: SettingsDetail? = null,
    val url: String? = null,
    val practice: Boolean = false,
    val swipeToReply: Boolean = false,
)

/**
 * One screen of the tour, in reading order: a hero, a title, an optional [lead] sentence and a few [rows]. The
 * hero is [artwork], tinted like text when it is the White Noise [mark]. [icon] marks the screen in the screen list.
 */
internal enum class LearnScreen(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
    @param:DrawableRes val artwork: Int,
    val rows: List<LearnRow> = emptyList(),
    @param:StringRes val lead: Int? = null,
    val mark: Boolean = false,
) {
    Welcome(
        R.string.first_run_learn_title,
        R.drawable.ic_white_noise_mark,
        R.drawable.ic_white_noise_mark,
        lead = R.string.learn_screen_welcome_lead,
        mark = true,
    ),
    People(
        R.string.learn_screen_people_title,
        R.drawable.ic_qr_code_scanner,
        R.drawable.learn_connect,
        listOf(
            LearnRow(R.drawable.ic_settings_qr_code_2, R.string.learn_screen_people_share, SettingsDetail.ShareConnect),
            LearnRow(R.drawable.ic_qr_code_scanner, R.string.learn_screen_people_find),
            LearnRow(R.drawable.ic_group_add, R.string.learn_screen_people_invite),
            LearnRow(R.drawable.ic_person, R.string.learn_screen_people_profile, SettingsDetail.Profile),
        ),
    ),
    Groups(
        R.string.learn_screen_groups_title,
        R.drawable.ic_group_add,
        R.drawable.learn_groups,
        listOf(
            LearnRow(R.drawable.ic_group_add, R.string.learn_screen_groups_start),
            LearnRow(R.drawable.ic_add, R.string.learn_screen_groups_add),
            LearnRow(R.drawable.ic_alternate_email, R.string.learn_screen_groups_mention),
            LearnRow(R.drawable.ic_playlist_add_check, R.string.learn_screen_groups_poll),
        ),
    ),
    Reply(
        R.string.learn_screen_reply_title,
        R.drawable.ic_reply,
        R.drawable.learn_reply,
        listOf(
            LearnRow(R.drawable.ic_reply, R.string.learn_screen_reply_swipe, practice = true, swipeToReply = true),
            LearnRow(R.drawable.ic_add_reaction, R.string.learn_screen_reply_react, practice = true),
            LearnRow(R.drawable.ic_edit, R.string.learn_screen_reply_more),
        ),
    ),
    Send(
        R.string.learn_screen_send_title,
        R.drawable.ic_imagesmode,
        R.drawable.learn_sendmore,
        listOf(
            LearnRow(R.drawable.ic_add, R.string.learn_screen_send_attach),
            LearnRow(R.drawable.ic_voice_note, R.string.learn_screen_send_voice, SettingsDetail.VoiceNotes),
            LearnRow(R.drawable.ic_editor_crop, R.string.learn_screen_send_edit),
            LearnRow(R.drawable.ic_imagesmode, R.string.learn_screen_send_shared),
        ),
    ),
    Listen(
        R.string.learn_screen_listen_title,
        R.drawable.ic_record_voice_over,
        R.drawable.learn_listen,
        listOf(
            LearnRow(R.drawable.ic_text_fields, R.string.learn_screen_listen_transcribe, url = OSTT_ZAPSTORE_URL),
            LearnRow(R.drawable.ic_mic, R.string.learn_screen_listen_dictate, SettingsDetail.Composer),
            LearnRow(R.drawable.ic_text_to_speech, R.string.learn_screen_listen_read, SettingsDetail.TextToSpeech),
        ),
    ),
    Language(
        R.string.learn_screen_language_title,
        R.drawable.ic_translate,
        R.drawable.learn_translate,
        listOf(
            LearnRow(
                R.drawable.ic_translate,
                R.string.learn_screen_language_translate,
                url = OFFLINE_TRANSLATOR_ZAPSTORE_URL,
            ),
            LearnRow(R.drawable.ic_keyboard, R.string.learn_screen_language_write, SettingsDetail.Translation),
        ),
    ),
    Organized(
        R.string.learn_screen_organized_title,
        R.drawable.ic_folder,
        R.drawable.learn_organized,
        listOf(
            LearnRow(R.drawable.ic_search, R.string.learn_screen_organized_search),
            LearnRow(R.drawable.ic_folder, R.string.learn_screen_organized_folders, SettingsDetail.ChatFolders),
            LearnRow(R.drawable.ic_push_pin, R.string.learn_screen_organized_pin),
            LearnRow(R.drawable.ic_add_to_home_screen, R.string.learn_screen_organized_home),
        ),
    ),
    Privacy(
        R.string.learn_screen_privacy_title,
        R.drawable.ic_lock,
        R.drawable.learn_share,
        listOf(
            LearnRow(R.drawable.ic_lock, R.string.learn_screen_privacy_lock, SettingsDetail.DevicePrivacy),
            LearnRow(
                R.drawable.ic_screenshot_monitor,
                R.string.learn_screen_privacy_screenshots,
                SettingsDetail.DevicePrivacy,
            ),
            LearnRow(R.drawable.ic_timer, R.string.learn_screen_privacy_disappearing),
            LearnRow(
                R.drawable.ic_visibility_off,
                R.string.learn_screen_privacy_notifications,
                SettingsDetail.Notifications,
            ),
            LearnRow(R.drawable.ic_block, R.string.learn_screen_privacy_block, SettingsDetail.BlockedUsers),
        ),
    ),
    Account(
        R.string.learn_screen_account_title,
        R.drawable.ic_settings_key,
        R.drawable.learn_actions,
        listOf(
            LearnRow(R.drawable.ic_settings_key, R.string.learn_screen_account_key, SettingsDetail.AccountKeys),
            LearnRow(
                R.drawable.ic_settings_backup_restore,
                R.string.learn_screen_account_history,
                SettingsDetail.HistoryBackups,
            ),
            LearnRow(R.drawable.ic_devices, R.string.learn_screen_account_device, SettingsDetail.LinkedDevices),
            LearnRow(R.drawable.ic_switch_account, R.string.learn_screen_account_profiles),
        ),
    ),
    Yours(
        R.string.learn_screen_yours_title,
        R.drawable.ic_palette,
        R.drawable.learn_yours,
        listOf(
            LearnRow(R.drawable.ic_search, R.string.learn_screen_yours_search),
            LearnRow(R.drawable.ic_palette, R.string.learn_screen_yours_look, SettingsDetail.Appearance),
            LearnRow(R.drawable.ic_language, R.string.learn_screen_yours_language, SettingsDetail.Language),
            LearnRow(R.drawable.ic_tune, R.string.learn_screen_yours_chats, SettingsDetail.Chats),
            LearnRow(
                R.drawable.ic_notifications_active,
                R.string.learn_screen_yours_notifications,
                SettingsDetail.Notifications,
            ),
        ),
    ),
    Agents(
        R.string.learn_screen_agents_title,
        R.drawable.ic_ai_agents,
        R.drawable.learn_agents,
        listOf(
            LearnRow(R.drawable.ic_ai_agents, R.string.learn_screen_agents_connect, SettingsDetail.AiAgents),
            LearnRow(R.drawable.ic_chat, R.string.learn_screen_agents_message),
            LearnRow(R.drawable.ic_pending, R.string.learn_screen_agents_follow),
        ),
    ),
    BuiltOnMarmot(
        R.string.learn_screen_marmot_title,
        R.drawable.ic_forum,
        R.drawable.learn_marmot,
        listOf(
            LearnRow(R.drawable.ic_white_noise_mark, R.string.learn_screen_marmot_protocol),
            LearnRow(R.drawable.ic_group_add, R.string.learn_screen_marmot_apps, url = WhiteNoiseUrls.MARMOT_APPS),
            LearnRow(R.drawable.ic_dns, R.string.learn_screen_marmot_relays, SettingsDetail.Relays),
            LearnRow(R.drawable.ic_code, R.string.learn_screen_marmot_build, url = WhiteNoiseUrls.AWESOME_MARMOT),
        ),
    ),
    Explore(
        R.string.learn_screen_explore_title,
        R.drawable.ic_help,
        R.drawable.ic_white_noise_mark,
        listOf(
            LearnRow(R.drawable.ic_help, R.string.learn_screen_explore_hold),
            LearnRow(R.drawable.ic_support_agent, R.string.learn_screen_explore_help, SettingsDetail.HelpSupport),
        ),
        mark = true,
    ),
}
