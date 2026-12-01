package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * English labels, titles and buttons use sentence case (docs/android-ui-patterns.md). Scans every short
 * `<string>` in `values/` and fails on a capitalised word after the first one, unless it is a
 * proper noun, an acronym, or the string names another control by its label.
 */
class SentenceCaseStringsTest {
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

    @Test
    fun checkRejectsTitleCaseAndKeepsProperNounsAndAcronyms() {
        assertEquals(listOf("Folder"), titleCaseWords("Edit Folder"))
        assertEquals(listOf("Changes"), titleCaseWords("Discard Changes"))
        assertEquals(listOf("Changes"), titleCaseWords("Discard Changes?"))
        assertEquals(emptyList<String>(), titleCaseWords("Edit folder"))
        assertEquals(emptyList<String>(), titleCaseWords("Invite to White Noise"))
        assertEquals(emptyList<String>(), titleCaseWords("Scan QR code"))
        assertEquals(emptyList<String>(), titleCaseWords("Profile ready · Optional details available"))
        assertEquals(emptyList<String>(), titleCaseWords("Use default (Off)"))
        assertEquals(emptyList<String>(), titleCaseWords("This is a sentence. It Can Say Anything."))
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
            setOf("White", "Noise", "Amber", "GitHub", "Zapstore", "Tor", "Android", "Marmot", "Nostr", "Google")

        /** Strings that quote another control's label or name a third-party product. */
        val ALLOWED_KEYS =
            setOf(
                "add_conversation_to_home_screen",
                "agent_connector_claude_name",
                "agent_connector_claude_subtitle",
                "agent_connector_codex_subtitle",
                "agent_connector_goose_subtitle",
                "agent_connector_hermes_subtitle",
                "allow_chat_screenshots_subtitle",
                "dictation_finish_manual",
                "dictation_notification_text",
                "dictation_ostt_recommendation_title",
                "dictation_permission_denied_permanently",
                "group_image_search_preview_subtitle_ready",
                "learn_open_share",
                "notification_profile_add_tile",
                "notification_profile_name_placeholder",
                "notification_tone_ding",
                "notification_tone_pulse",
                "settings_open_share_connect_for",
                "toast_couldnt_update_security_privacy",
            )

        private val SENTENCE = Regex("""[.!?:]\s|\.$""")
        private val SEGMENT_BREAK = Regex("""[·()]""")
        private val WORD = Regex("""[A-Za-z][\w'’-]*""")

        /** Capitalised words after each label segment's first word that are not proper nouns or acronyms. */
        fun titleCaseWords(text: String): List<String> {
            if (text.length > MAX_LABEL_LENGTH || SENTENCE.containsMatchIn(text)) return emptyList()
            return text.split(SEGMENT_BREAK).flatMap { segment ->
                WORD
                    .findAll(segment)
                    .map { it.value }
                    .drop(1)
                    .filter { word ->
                        word.length > 1 && word[0].isUpperCase() && !word[1].isUpperCase() && word !in PROPER_NOUNS
                    }.toList()
            }
        }
    }
}
