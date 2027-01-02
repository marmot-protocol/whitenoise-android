package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * English labels, titles and buttons use sentence case (docs/android-ui-patterns.md). Checks short
 * labels at the start of `<string>` values for capitals after the first word, with exceptions for
 * proper nouns, acronyms and strings that reference other controls.
 */
class SentenceCaseStringsTest {
    /** Report each resource whose label uses title case. */
    @Test
    fun englishLabelsUseSentenceCase() {
        val failures =
            englishStrings()
                .filterKeys { it !in ALLOWED_KEYS }
                .mapNotNull { (name, text) ->
                    titleCaseWords(text).takeIf { it.isNotEmpty() }?.let { "$name: \"$text\" (${it.joinToString()})" }
                }
        assertTrue(
            "Use sentence case for these English strings, or allow-list a proper noun:\n" +
                failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }

    /** Labels remain checked when they end in punctuation or introduce a longer description. */
    @Test
    fun checkRejectsTitleCaseAndKeepsProperNounsAndAcronyms() {
        assertEquals(listOf("Folder"), titleCaseWords("Edit Folder"))
        assertEquals(listOf("Folder"), titleCaseWords("Edit Folder."))
        assertEquals(
            listOf("Folder"),
            titleCaseWords("Edit Folder: Choose a name and the chats that belong in this folder."),
        )
        assertEquals(listOf("Changes"), titleCaseWords("Discard Changes"))
        assertEquals(listOf("Changes"), titleCaseWords("Discard Changes?"))
        assertEquals(emptyList<String>(), titleCaseWords("Edit folder"))
        assertEquals(emptyList<String>(), titleCaseWords("Invite to White Noise"))
        assertEquals(emptyList<String>(), titleCaseWords("Scan QR code"))
        assertEquals(emptyList<String>(), titleCaseWords("Metered Wi-Fi"))
        assertEquals(listOf("Settings"), titleCaseWords("Metered Wi-Fi Settings"))
        assertEquals(emptyList<String>(), titleCaseWords("Profile ready · Optional details available"))
        assertEquals(emptyList<String>(), titleCaseWords("Use default (Off)"))
        assertEquals(emptyList<String>(), titleCaseWords("This is a sentence. It Can Say Anything."))
        assertEquals(emptyList<String>(), titleCaseWords("<b>Lock White Noise</b> with your screen lock."))
        assertEquals(listOf("Theme"), titleCaseWords("<b>Change the Theme</b>."))
    }

    private fun englishStrings(): Map<String, String> {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        return appModuleFile("src/main/res/values")
            .listFiles { file: File -> file.isFile && file.extension == "xml" }
            .orEmpty()
            .sortedBy { it.name }
            .flatMap { file ->
                val nodes = builder.parse(file).documentElement.getElementsByTagName("string")
                (0 until nodes.length).map { nodes.item(it) as Element }
            }.associate { it.getAttribute("name") to it.textContent.trim() }
    }

    private companion object {
        const val MAX_LABEL_LENGTH = 48

        /** Words that keep their capital: product, platform and service names. */
        val PROPER_NOUNS =
            setOf(
                "Amber",
                "Android",
                "Apple",
                "GitHub",
                "Google",
                "Lightning",
                "Linux",
                "Mac",
                "Markdown",
                "Marmot",
                "Noise",
                "Nostr",
                "Orbot",
                "TeX",
                "Tor",
                "White",
                "Wi-Fi",
                "Zapstore",
            )

        /** Strings that quote another control's label or name a third-party product. */
        val ALLOWED_KEYS =
            setOf(
                "add_conversation_to_home_screen",
                "allow_chat_screenshots_subtitle",
                "audio_transcription_provider_unavailable",
                "device_repair_confirm_in_screen",
                "dictation_finish_manual",
                "dictation_notification_text",
                "dictation_ostt_recommendation_title",
                "dictation_permission_denied_permanently",
                "dictation_settings_explainer_offline",
                "explanation_message_action_share",
                "explanation_settings_profile_row",
                "group_image_search_preview_subtitle_ready",
                "hidden_list_clear_title",
                "key_export_expired_body",
                "learn_open_setting",
                "learn_screen_marmot_help",
                "learn_screen_yours_notifications",
                "native_push_google_play_unavailable_subtitle",
                "native_push_subtitle",
                "notification_delivery_push_detail",
                "notification_profile_add_tile",
                "notification_profile_add_tile_detail",
                "notification_profile_name_placeholder",
                "notification_tone_ding",
                "notification_tone_pulse",
                "photo_editor_original_edited",
                "pinned_shortcut_failed",
                "settings_open_share_connect_for",
                "sign_in_link_here",
                "smart_folder_unread_hint",
                "speech_choose_engine",
                "toast_couldnt_update_security_privacy",
                "translation_connection_failed",
                "translation_engine_update_required",
                "translation_incompatible_engine",
                "translation_install_engine",
                "translation_install_perfect",
                "translation_open_engine",
                "translation_open_perfect",
                "translation_perfect_busy",
                "translation_perfect_connection_failed",
                "translation_perfect_incompatible",
                "translation_perfect_open_failed",
                "translation_perfect_stopped",
                "translation_provider_offline",
                "translation_provider_perfect",
                "translation_service_stopped",
            )

        private val MARKUP = Regex("""</?[a-z]+>""")
        private val DETAIL_BREAK = Regex("""[.!?:…]\s+""")
        private val SEGMENT_BREAK = Regex("""[·()]""")
        private val WORD = Regex("""(?<![\w#])[A-Za-z][\w'’-]*""")

        /** Capitalised words after each label segment's first word that are not proper nouns or acronyms. */
        fun titleCaseWords(text: String): List<String> {
            // Inline markup such as <b> is not a word, so the first word is the first word of the visible text.
            val label = text.replace(MARKUP, "").split(DETAIL_BREAK, limit = 2).first()
            return label.split(SEGMENT_BREAK).filter { it.length <= MAX_LABEL_LENGTH }.flatMap { segment ->
                WORD
                    .findAll(segment)
                    .map { it.value }
                    .drop(1)
                    .filter { word ->
                        val noun = word.removeSuffix("’s").removeSuffix("'s")
                        word.length > 1 && word[0].isUpperCase() && !word[1].isUpperCase() && noun !in PROPER_NOUNS
                    }.toList()
            }
        }
    }
}
