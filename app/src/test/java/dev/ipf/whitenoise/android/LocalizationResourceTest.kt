package dev.ipf.whitenoise.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

@Suppress("LargeClass") // Locale parity guards share one resource fixture harness.
class LocalizationResourceTest {
    @Test
    fun defaultUserVisibleStringsUseSignInAndSignOutTerminology() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val forbiddenTerminology = Regex("\\b(?:login|log\\s+in|logout|log\\s+out)\\b", RegexOption.IGNORE_CASE)
        val strings = parseStringsResource(File(resDir, "values"))

        val offendingKeys =
            strings.strings
                .filterValues { forbiddenTerminology.containsMatchIn(it) }
                .keys

        assertTrue("User-visible strings use login/logout terminology: $offendingKeys", offendingKeys.isEmpty())
    }

    /** Guards Support and inbox guidance against retired receiving-relay phrasing across shipped locales. */
    @Test
    fun defaultAndItalianStringsAvoidRetiredReceivingRelayTerminology() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val retiredEnglish = Regex("\\breceiving relays?\\b", RegexOption.IGNORE_CASE)
        val englishStrings = parseStringsResource(File(resDir, "values")).strings
        val offendingEnglish = englishStrings.filterValues { retiredEnglish.containsMatchIn(it) }.keys
        assertTrue(
            "Default English strings use retired receiving-relay phrasing: $offendingEnglish",
            offendingEnglish.isEmpty(),
        )
        val publishNewLabel = englishStrings.getValue("developer_publish_new")
        assertTrue(
            "no_key_packages_found_help must cite developer_publish_new ($publishNewLabel)",
            englishStrings.getValue("no_key_packages_found_help").contains(publishNewLabel),
        )
        val retiredItalian = Regex("\\brelay di ricezione\\b", RegexOption.IGNORE_CASE)
        val offendingItalian =
            parseStringsResource(File(resDir, "values-it"))
                .strings
                .filterValues { retiredItalian.containsMatchIn(it) }
                .keys
        assertTrue(
            "Italian strings use retired receiving-relay phrasing: $offendingItalian",
            offendingItalian.isEmpty(),
        )
        assertLocalizedSupportRelayTerminology(resDir)
        assertChineseKeyAndSignInTerminology(resDir)
    }

    /** Ensures Support relay strings stay internally consistent with each locale's relay term. */
    private fun assertLocalizedSupportRelayTerminology(resDir: File) {
        val supportRelayKeys =
            listOf(
                "support_relays_attention",
                "support_open_relays",
                "support_relays_review",
                "support_receiving_relay_required",
                "support_relays_loading",
                "support_relays_unavailable",
            )
        val spanishStrings = parseStringsResource(File(resDir, "values-es")).strings
        val spanishRelays = Regex("\\brelays?\\b", RegexOption.IGNORE_CASE)
        val spanishRetired = Regex("recepci", RegexOption.IGNORE_CASE)
        val spanishRele = Regex("(?<!\\p{L})relés?(?!\\p{L})", RegexOption.IGNORE_CASE)
        listOf("support_relays_review", "support_receiving_relay_required").forEach { key ->
            val value = spanishStrings.getValue(key)
            assertTrue("Spanish $key must use relé/relés: $value", !spanishRelays.containsMatchIn(value))
            assertTrue("Spanish $key must name relé/relés: $value", spanishRele.containsMatchIn(value))
            assertTrue("Spanish $key must avoid recepción: $value", !spanishRetired.containsMatchIn(value))
            assertTrue("Spanish $key must cite bandeja de entrada: $value", value.contains("bandeja de entrada", true))
        }
        val forbiddenByLocale =
            listOf(
                Triple("values-pt", Regex("relés?", RegexOption.IGNORE_CASE), "Portuguese Support must use relays"),
                Triple("values-ru", Regex("ретранслятор", RegexOption.IGNORE_CASE), "Russian Support must use реле"),
                Triple("values-zh", Regex("中继(?!器)"), "Simplified Chinese Support must use 中继器"),
                Triple("values-b+zh+Hant", Regex("中繼(?!站)"), "Traditional Chinese Support must use 中繼站"),
            )
        forbiddenByLocale.forEach { (localeDir, forbidden, message) ->
            val strings = parseStringsResource(File(resDir, localeDir)).strings
            supportRelayKeys.forEach { key ->
                val value = strings.getValue(key)
                assertTrue("$message ($key): $value", !forbidden.containsMatchIn(value))
            }
        }
    }

    /** Ensures Chinese key-package and Traditional Chinese sign-in copy match locale terminology. */
    private fun assertChineseKeyAndSignInTerminology(resDir: File) {
        val zhStrings = parseStringsResource(File(resDir, "values-zh")).strings
        listOf("support_relays_review", "support_receiving_relay_required").forEach { key ->
            val value = zhStrings.getValue(key)
            assertTrue("Simplified Chinese $key must use 收件箱中继器: $value", value.contains("收件箱中继器"))
        }
        assertTrue(
            "Simplified Chinese no_key_packages_found_help must cite developer_publish_new",
            zhStrings.getValue("no_key_packages_found_help").contains(zhStrings.getValue("developer_publish_new")),
        )
        val zhHantStrings = parseStringsResource(File(resDir, "values-b+zh+Hant")).strings
        listOf("support_relays_review", "support_receiving_relay_required").forEach { key ->
            val value = zhHantStrings.getValue(key)
            assertTrue("Traditional Chinese $key must use 收件匣中繼站: $value", value.contains("收件匣中繼站"))
        }
        assertTrue(
            "Traditional Chinese no_key_packages_found_help must cite developer_publish_new",
            zhHantStrings
                .getValue("no_key_packages_found_help")
                .contains(zhHantStrings.getValue("developer_publish_new")),
        )
        listOf("onboarding_enter_private_key", "sign_in_secret_key_help").forEach { key ->
            val value = zhHantStrings.getValue(key)
            assertTrue("Traditional Chinese $key must use 私鑰 instead of 私密金鑰: $value", !value.contains("私密金鑰"))
        }
    }

    @Test
    fun localizedStringFilesHaveTheSameKeysAsDefaultEnglish() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val defaultKeys = resourceNames(File(resDir, "values"))

        resDir
            .listFiles()
            .orEmpty()
            .filter {
                it.isDirectory &&
                    it.name.startsWith("values-") &&
                    File(it, "strings.xml").exists()
            }.forEach { localized ->
                assertEquals(localized.path, defaultKeys, resourceNames(localized))
            }
    }

    @Test
    fun localizedStringFilesDoNotCopyEnglishUserVisibleText() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val english = parseStringsResource(File(resDir, "values"))

        resDir
            .listFiles()
            .orEmpty()
            .filter {
                it.isDirectory &&
                    it.name.startsWith("values-") &&
                    File(it, "strings.xml").exists()
            }.forEach { localized ->
                val copiedKeys =
                    copiedEnglishResourceKeys(
                        english = english,
                        localized = parseStringsResource(localized),
                        localeDirName = localized.name,
                    )

                assertTrue("${localized.path} copies English for $copiedKeys", copiedKeys.isEmpty())
            }
    }

    @Test
    fun missingPluralResourceNameIsDetectedByParityCheck() {
        val resDir =
            writeFixtureResDir(
                defaultStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="hello">Hello</string>
                        <plurals name="items_count">
                            <item quantity="one">%d item</item>
                            <item quantity="other">%d items</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="hello">Bonjour</string>
                    </resources>
                    """.trimIndent(),
            )

        val defaultKeys = resourceNames(File(resDir, "values/strings.xml"))
        val localizedKeys = resourceNames(File(resDir, "values-fr/strings.xml"))

        assertTrue(defaultKeys.plurals.contains("items_count"))
        assertNotEquals(defaultKeys, localizedKeys)
    }

    @Test
    fun mismatchedStringAndPluralResourceTypesAreDetectedByParityCheck() {
        val resDir =
            writeFixtureResDir(
                defaultStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <plurals name="items_count">
                            <item quantity="one">%d item</item>
                            <item quantity="other">%d items</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="items_count">%d éléments</string>
                    </resources>
                    """.trimIndent(),
            )

        val defaultKeys = resourceNames(File(resDir, "values/strings.xml"))
        val localizedKeys = resourceNames(File(resDir, "values-fr/strings.xml"))

        assertNotEquals(defaultKeys, localizedKeys)
    }

    @Test
    fun nonTranslatablePluralIsExcludedFromParityCheck() {
        val resDir =
            writeFixtureResDir(
                defaultStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="hello">Hello</string>
                        <plurals name="internal_count" translatable="false">
                            <item quantity="one">%d item</item>
                            <item quantity="other">%d items</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <string name="hello">Bonjour</string>
                    </resources>
                    """.trimIndent(),
            )

        val defaultKeys = resourceNames(File(resDir, "values/strings.xml"))
        val localizedKeys = resourceNames(File(resDir, "values-fr/strings.xml"))

        assertEquals(defaultKeys, localizedKeys)
    }

    @Test
    fun copiedEnglishPluralItemTextIsDetected() {
        val resDir =
            writeFixtureResDir(
                defaultStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <plurals name="items_count">
                            <item quantity="one">%d item</item>
                            <item quantity="other">%d items</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <plurals name="items_count">
                            <item quantity="few">%d items</item>
                            <item quantity="other">%d éléments</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
            )

        val copiedKeys =
            copiedEnglishResourceKeys(
                englishFile = File(resDir, "values/strings.xml"),
                localizedFile = File(resDir, "values-fr/strings.xml"),
                localeDirName = "values-fr",
            )

        assertEquals(setOf("items_count[few]"), copiedKeys)
    }

    @Test
    fun differingPluralQuantitySetsAreAccepted() {
        val resDir =
            writeFixtureResDir(
                defaultStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <plurals name="items_count">
                            <item quantity="one">%d item</item>
                            <item quantity="other">%d items</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedStrings =
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <resources>
                        <plurals name="items_count">
                            <item quantity="one">%d элемент</item>
                            <item quantity="few">%d элемента</item>
                            <item quantity="many">%d элементов</item>
                            <item quantity="other">%d элементов</item>
                        </plurals>
                    </resources>
                    """.trimIndent(),
                localizedDirName = "values-ru",
            )

        val defaultKeys = resourceNames(File(resDir, "values/strings.xml"))
        val localizedKeys = resourceNames(File(resDir, "values-ru/strings.xml"))

        assertEquals(defaultKeys, localizedKeys)
        assertTrue(
            copiedEnglishResourceKeys(
                englishFile = File(resDir, "values/strings.xml"),
                localizedFile = File(resDir, "values-ru/strings.xml"),
                localeDirName = "values-ru",
            ).isEmpty(),
        )
    }

    /** Keeps protocol jargon out of user-visible UI copy. */
    @Test
    fun userVisibleStringsDoNotExposeRawNipIdentifiers() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }

        val resourceFiles =
            buildList {
                add(File(resDir, "values/strings.xml"))
                resDir
                    .listFiles()
                    .orEmpty()
                    .filter { it.isDirectory && it.name.startsWith("values-") }
                    .map { File(it, "strings.xml") }
                    .filter { it.exists() }
                    .forEach { add(it) }
            }

        val offenders =
            resourceFiles.flatMap { file ->
                userVisibleValues(file)
                    .filter { (_, value) -> forbiddenNipPattern.containsMatchIn(value) }
                    .map { (key, value) -> "${file.path}: $key=\"$value\"" }
            }

        assertTrue(
            "User-visible string values must not expose raw NIP identifiers. Replace other identifiers with a " +
                "human-readable description (see #381). Offenders:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /** Refused-invite guidance must quote the exact localized Check inbox relays button label in every locale. */
    @Test
    fun refusedInviteInstructionsQuoteLocalizedCheckInboxRelaysLabel() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val dirs =
            buildList {
                add(File(resDir, "values"))
                resDir
                    .listFiles()
                    .orEmpty()
                    .filter { it.isDirectory && it.name.startsWith("values-") && File(it, "strings.xml").exists() }
                    .sortedBy { it.name }
                    .forEach(::add)
            }
        val mismatches =
            dirs.mapNotNull { dir ->
                val strings = parseStringsResource(dir).strings
                val checkLabel =
                    strings["relay_health_check"]
                        ?: return@mapNotNull "${dir.name}: missing relay_health_check"
                val instructions =
                    strings["group_invite_inbox_instructions_refused_terminal"]
                        ?: return@mapNotNull "${dir.name}: missing group_invite_inbox_instructions_refused_terminal"
                if (checkLabel !in instructions) {
                    "${dir.name}: \"$checkLabel\" not found in \"$instructions\""
                } else {
                    null
                }
            }
        assertTrue(
            "Refused-invite instructions mismatch relay_health_check:\n${mismatches.joinToString("\n")}",
            mismatches.isEmpty(),
        )
    }

    private fun resourceNames(file: File): ResourceNames {
        val content = parseStringsResource(file)
        return ResourceNames(strings = content.strings.keys, plurals = content.plurals.keys)
    }

    private fun copiedEnglishResourceKeys(
        englishFile: File,
        localizedFile: File,
        localeDirName: String,
    ): Set<String> =
        copiedEnglishResourceKeys(
            english = parseStringsResource(englishFile),
            localized = parseStringsResource(localizedFile),
            localeDirName = localeDirName,
        )

    private fun copiedEnglishResourceKeys(
        english: StringsFileContent,
        localized: StringsFileContent,
        localeDirName: String,
    ): Set<String> {
        val localeExemptions = localeScopedAllowedKeys[localeDirName].orEmpty()

        val copiedStringKeys =
            localized.strings
                .filter { (key, value) ->
                    key !in identicalValueAllowedKeys &&
                        key !in localeExemptions &&
                        value.isNotBlank() &&
                        value == english.strings[key]
                }.keys

        val copiedPluralKeys =
            localized.plurals.flatMap { (name, localizedQuantities) ->
                if (name in identicalValueAllowedKeys || name in localeExemptions) {
                    emptyList()
                } else {
                    val englishValues = english.plurals[name].orEmpty().values
                    localizedQuantities
                        .filter { (_, localizedValue) ->
                            localizedValue.isNotBlank() &&
                                localizedValue in englishValues
                        }.map { (quantity, _) -> "$name[$quantity]" }
                }
            }

        return copiedStringKeys + copiedPluralKeys.toSet()
    }

    private data class StringsFileContent(
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>,
    )

    private data class ResourceNames(
        val strings: Set<String>,
        val plurals: Set<String>,
    )

    private fun parseStringsFile(file: File): StringsFileContent {
        val document =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
        val strings =
            buildMap {
                val nodes = document.getElementsByTagName("string")
                for (index in 0 until nodes.length) {
                    val item = nodes.item(index)
                    // translatable="false" strings (format-only or fixed keywords)
                    // live in the default values only and must not be replicated to
                    // locale files, so they are not part of the parity contract.
                    if (item.attributes.getNamedItem("translatable")?.nodeValue == "false") continue
                    put(item.attributes.getNamedItem("name").nodeValue, item.textContent)
                }
            }

        val plurals =
            buildMap {
                val nodes = document.getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index)
                    if (node.attributes.getNamedItem("translatable")?.nodeValue == "false") continue
                    val name = node.attributes.getNamedItem("name").nodeValue
                    val quantities =
                        buildMap {
                            val items = node.childNodes
                            for (i in 0 until items.length) {
                                val child = items.item(i)
                                if (child.nodeName == "item") {
                                    val quantity =
                                        child.attributes?.getNamedItem("quantity")?.nodeValue
                                            ?: "unknown"
                                    put(quantity, child.textContent)
                                }
                            }
                        }
                    put(name, quantities)
                }
            }

        return StringsFileContent(strings = strings, plurals = plurals)
    }

    private fun parseStringsResource(fileOrDirectory: File): StringsFileContent {
        if (fileOrDirectory.isFile) return parseStringsFile(fileOrDirectory)
        val contents =
            fileOrDirectory
                .listFiles { file -> file.isFile && file.extension == "xml" }
                .orEmpty()
                .sortedBy { it.name }
                .map(::parseStringsFile)
        return StringsFileContent(
            strings = contents.flatMap { it.strings.entries }.associate { it.toPair() },
            plurals = contents.flatMap { it.plurals.entries }.associate { it.toPair() },
        )
    }

    private fun writeFixtureResDir(
        defaultStrings: String,
        localizedStrings: String,
        localizedDirName: String = "values-fr",
    ): File {
        val resDir = Files.createTempDirectory("localization-resource-test").toFile()
        val valuesDir = File(resDir, "values").also { it.mkdirs() }
        val localizedDir = File(resDir, localizedDirName).also { it.mkdirs() }
        File(valuesDir, "strings.xml").writeText(defaultStrings)
        File(localizedDir, "strings.xml").writeText(localizedStrings)
        return resDir
    }

    // Extracts every *user-visible* localized resource value: plain <string>
    // entries plus the <item> children of <plurals> and <string-array>. Unlike
    // parseStringsFile (used for the key-parity contract, which keys on
    // <string> and <plurals> names but not per-quantity categories), this
    // powers the NIP guard so a raw NIP token
    // cannot slip in through a quantity string or array item. translatable=
    // "false" strings are included here because they are still rendered to the
    // user; only their absence from locale files is exempt from parity, not
    // their content from the NIP audit. Keys are made unique per source:
    // "<name>" for strings, "<name>[<quantity>]" for plurals items, and
    // "<name>[<index>]" for string-array items.
    private fun userVisibleValues(file: File): Map<String, String> {
        val document =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(file)
        return buildMap {
            val strings = document.getElementsByTagName("string")
            for (index in 0 until strings.length) {
                val item = strings.item(index)
                put(item.attributes.getNamedItem("name").nodeValue, item.textContent)
            }

            val plurals = document.getElementsByTagName("plurals")
            for (index in 0 until plurals.length) {
                val node = plurals.item(index)
                val name = node.attributes.getNamedItem("name").nodeValue
                val items = node.childNodes
                for (i in 0 until items.length) {
                    val child = items.item(i)
                    if (child.nodeName == "item") {
                        val quantity =
                            child.attributes?.getNamedItem("quantity")?.nodeValue ?: "unknown"
                        put("$name[$quantity]", child.textContent)
                    }
                }
            }

            val arrays = document.getElementsByTagName("string-array")
            for (index in 0 until arrays.length) {
                val node = arrays.item(index)
                val name = node.attributes.getNamedItem("name").nodeValue
                val items = node.childNodes
                var seen = 0
                for (i in 0 until items.length) {
                    val child = items.item(i)
                    if (child.nodeName == "item") {
                        put("$name[$seen]", child.textContent)
                        seen++
                    }
                }
            }
        }
    }

    private companion object {
        // Matches raw NIP specification identifiers in user-visible copy:
        // "NIP-05", "NIP_44", "NIP 65", "NIP - 65", "NIP65", etc., plus the
        // deprecated "NIP-EE" naming. Case-insensitive. The leading `\b` plus
        // the requirement that "NIP" be followed by a separator/whitespace or
        // the number avoids false positives inside larger words such as
        // "SNIP-65" or "NIPSTER 65", while still tolerating the hyphen /
        // underscore / space (and spaced "NIP - 65") separators a translator
        // might introduce.
        val forbiddenNipPattern =
            Regex("""\bNIP(?:\s*[-_]\s*|\s+)?(?:\d+|EE)\b""", RegexOption.IGNORE_CASE)

        val identicalValueAllowedKeys =
            setOf(
                // Two translated labels joined by locale-independent punctuation.
                "developer_work_status",
                // Read-aloud minutes and seconds, each already translated, joined by a space
                // where a locale needs no word such as "and".
                "tts_bar_spoken_minutes_seconds",
                // A group-change notice joins its translated headline and reason with a full stop, which only the
                // Chinese locales change.
                "group_change_notice_detail",
                // The departure confirmation joins its count sentence and the direct-chat sentence with a space, which
                // only the Chinese locales drop.
                "chat_departure_confirm_with_forget_dm",
                // Two translated labels joined by a middle dot, which every shipped locale keeps.
                "smart_folder_group_summary",
                // A rule's label and value, joined by a colon that only French and Chinese write differently.
                "smart_folder_condition_summary",
                // A widget row's account and chat names, joined by a colon that only French and Chinese write
                // differently.
                "widget_row_account_chat",
                // A member name and translated device warning use the same locale-specific colon.
                "group_member_device_warning_description",
                // The mention control and its unread count, joined by a comma that only the Chinese locales change.
                "conversation_jump_to_mention_label",
                // The list separator for the people a group change affects; only the Chinese locales use "、".
                "group_change_question_people_separator",
                // "Audio" is the established media label in German, Spanish, French and Italian.
                "library_audio",
                // Pure positional-format string ("current/total"); no
                // translatable text, identical across every locale by design.
                "conversation_search_match_count",
                // "Label (count)" confirm format; only the Chinese locales use full-width brackets.
                "selection_confirm_with_count",
                // Aspect ratios and dimension formats are locale-independent;
                // Original/Standard are established photo-quality labels in
                // several supported languages.
                "photo_editor_crop_original",
                "photo_editor_crop_square",
                "photo_editor_crop_four_three",
                "photo_editor_crop_three_four",
                "photo_editor_crop_sixteen_nine",
                "photo_editor_crop_nine_sixteen",
                "photo_editor_quality_standard",
                "photo_editor_quality_original",
                "photo_editor_effective_quality",
                // Dialog confirm button; "OK" is shared verbatim across most locales.
                "ok",
                "admin",
                "app_name",
                // Standard file-format abbreviations are intentionally kept
                // identical in every locale.
                "attachment_type_android_package",
                "attachment_type_pdf",
                // In-app brand wordmark; the product name "White Noise" is kept
                // identical across every locale.
                "white_noise",
                // Bundled sound names are stable product labels in Android's sound picker.
                "notification_tone_ding",
                "notification_tone_pulse",
                "app_preferences",
                "actions",
                "bytes_count",
                "edit_history_original",
                "edit_history_version_label",
                "generic_message",
                "invitation",
                "key_packages",
                "language_chinese_simplified",
                "language_chinese_traditional",
                "language_english",
                "language_finnish",
                "language_french",
                "language_german",
                "language_italian",
                "language_portuguese",
                "language_russian",
                "language_spanish",
                "language_turkish",
                "live",
                "message",
                "message_info_status",
                "mls",
                "no",
                "notification_channel_messages",
                // "Mentions" is the same word in French as in English.
                "notification_channel_mentions",
                // "Saturation" is the standard HSV term in both French and English.
                "color_picker_saturation",
                "notification_sender_in_group",
                "notifications",
                "online",
                "ref",
                "relay_health",
                "new_chat_optional_section",
                "relays",
                "settings_version_label",
                "status",
                "theme_amoled",
                "theme_system",
                "total",
                // Some translations may legitimately match English for
                // some keys/locales (e.g. "Video" in many languages, "Foto"
                // in DE/ES/IT/PT). Keep just the brand-shared tokens here
                // — everything else gets a real translation enforced by
                // localizedStringFilesDoNotCopyEnglishUserVisibleText.
                // Field names in a cut note that read the same as English in some locales
                // ("Text" in DE, "Plan" in DE/ES/FR/TR, "Error" in ES, "Description" and
                // "Questions" in FR, "Input" in IT).
                "agent_cut_name_text",
                "agent_cut_name_plan",
                "agent_cut_name_error",
                "agent_cut_name_questions",
                "agent_cut_name_description",
                "agent_cut_name_input",
                // An opened agent error with no title reads "Error", the same word in ES.
                "agent_error_title",
                "reply_media_photo",
                "reply_media_video",
                // The in-app camera's mode names: "Video" in DE/IT/TR and "Photo" in FR.
                "camera_mode_photo",
                "camera_mode_video",
                "reply_media_voice",
                "reply_media_document",
                "toast_couldnt_process_video",
                // Brand / loan-word tokens in the auto-download matrix (#407)
                // that are legitimately identical to English in several
                // locales: "Wi-Fi"/"Roaming" as borrowed terms and the media
                // type names ("Audio", "Video", and "Images"/"Documents" in
                // French) that share spelling with English.
                "network_wifi",
                "network_roaming",
                // Notification delivery mode values: "Push" is the platform term and
                // "Local" shares spelling with English in ES/FR/PT.
                "notification_delivery_value_local",
                "notification_delivery_value_push",
                "media_type_images",
                "media_type_audio",
                "media_type_video",
                "media_type_documents",
                // Shared-media tab labels that are loan-words / spelled the same
                // in some locales ("Images" in French, "Videos" in German).
                "shared_media_tab_images",
                "shared_media_tab_videos",
                // Call quick-action labels: "Audio"/"Video" are loan words
                // spelled identically in several locales (DE/ES/FR/IT).
                "quick_action_audio",
                "quick_action_video",
                "app_self_update_resolving",
                "app_self_update_resolving_body",
                "app_self_update_confirm_title",
                "app_self_update_confirm_message",
                "app_self_update_download",
                "app_self_update_downloading",
                "app_self_update_download_progress",
                "app_self_update_download_progress_unknown_total",
                "app_self_update_cancel",
                "app_self_update_retry",
                "app_self_update_install",
                "app_self_update_ready_title",
                "app_self_update_ready_message",
                "app_self_update_hash_mismatch",
                "app_self_update_download_failed",
                "app_self_update_resolve_failed",
                "app_self_update_no_asset",
                "app_self_update_install_failed",
                "app_self_update_permission_title",
                "app_self_update_permission_message",
                "app_self_update_error_title",
                "app_self_update_size_unknown",
            )

        // Exemptions that are valid only for SPECIFIC locales, keyed by the
        // `values-<locale>` directory name. Unlike [identicalValueAllowedKeys]
        // (which waives the copied-English check for every locale), these waive
        // it only where the match is legitimate — so a regression that copies
        // English into a different locale for the same key still fails.
        //
        // "minute(s)" is spelled identically in French: the unit label, the
        // custom-duration format, and the "5 minutes" preset legitimately match
        // English there — but nowhere else (de "Minuten", es "minutos", …).
        val localeScopedAllowedKeys: Map<String, Set<String>> =
            mapOf(
                "values-de" to
                    setOf(
                        // "Sticker" is the standard German word.
                        "sticker",
                        "sticker_alt",
                        "sticker_with_emoji",
                        // "Version" is the German word for the About version label.
                        "about_version",
                        // "Details" is also the standard German label for additional information.
                        "setup_details",
                        "peer_key_details",
                        // "Album" is the German word for "album", and the
                        // counted-preview format is punctuation-only here.
                        "media_album",
                        "media_counted_format",
                        "chat_folder_name_label",
                        // Standard German technical/file-type terms.
                        "attachment_type_text",
                        "attachment_type_code",
                        "attachment_type_audio",
                        "attachment_type_video",
                        // "Emoji" is the standard German loan word.
                        "group_image_source_emoji",
                        // "System" is the German word for the system font choice.
                        "appearance_font_system",
                        // "Audio" is the same word in this locale.
                        "download_audio",
                        // "Videos" is the same word in German.
                        "download_videos",
                        // "Name" is the German word for "name".
                        "name",
                        // "Agent" is the German word for the composer's agent shortcut and agent badge.
                        "agent_composer_shortcut",
                        "agent_account_badge_label",
                        // "Offline" is the usual German word for a service that is not running.
                        "agent_offline",
                        // "Downloads" is the standard German folder name on Android.
                        "storage_document_destination_downloads",
                        // "Minute" is the German word for the time-picker minute field label.
                        "composer_timestamp_minute_label",
                        // "Standard" is the standard German word for the non-quantum badge.
                        "classical_badge",
                    ),
                "values-es" to
                    setOf(
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // "sticker" is the established Spanish term in messaging apps.
                        "sticker",
                        "sticker_alt",
                        "stickers_title",
                        "sticker_pack_count",
                        // "chat"/"chats" are common loan words in Spanish.
                        "archived_chats_count",
                        "chat_folder_chat_count",
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                        // "Audio" is the standard Spanish media-type term.
                        "attachment_type_audio",
                        // "Color" is also the Spanish word for colour.
                        "color_swatch_description",
                        // "Audio" is the same word in this locale.
                        "download_audio",
                    ),
                "values-fr" to
                    setOf(
                        // "PDF · 12 pages" is spelled the same in French.
                        "composer_pdf_pages",
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // "sticker" is the established French term in messaging apps.
                        "sticker",
                        "stickers_title",
                        "sticker_pack_count",
                        // "Date" is also the French word for the date-format group label.
                        "date_time_format_date",
                        // "minute"/"minutes" is the French word for the spoken read-aloud unit and minute input.
                        "tts_bar_spoken_minutes",
                        "composer_timestamp_minute_label",
                        // "Messages" is also the French plural.
                        "conversation_search_messages",
                        // Source is also the standard French provenance label.
                        "developer_package_source",
                        "nostr_highlight_source_label",
                        // "Agent" / "Agents" are the French words for the agent shortcuts and agent badge.
                        "agent_composer_shortcut",
                        "agent_account_badge_label",
                        "header_shortcut_agent",
                        // "Version" is spelled identically in French.
                        "about_version",
                        "disappearing_unit_minutes",
                        "disappearing_minutes_count",
                        "disappearing_5_minutes",
                        // "Contacts" is spelled identically in French.
                        "contacts",
                        // "Contact" is spelled identically in French.
                        "attach_contact",
                        // "Description" is spelled identically in French.
                        "chat_folder_description_label",
                        // "Album" is spelled identically in French, and the
                        // counted-preview format is punctuation-only here.
                        "media_album",
                        "media_counted_format",
                        // Standard French file-type terms/loan words.
                        "attachment_type_archive",
                        "attachment_type_document",
                        "attachment_type_code",
                        "attachment_type_audio",
                        "attachment_type_image",
                        // "Photos" is the standard French label.
                        "group_image_source_photos",
                        // "Action" is also the French word for action.
                        "color_preview_action",
                        // "Audio" is the same word in this locale.
                        "download_audio",
                        // "Photos" is the same word in French.
                        "download_photos",
                        // "Standard" is the same word in French.
                        "classical_badge",
                    ),
                "values-it" to
                    setOf(
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // "Relay" is the loan word Italian uses for relays everywhere else in the app.
                        "relay",
                        // "sticker" is the established Italian term in messaging apps.
                        "sticker",
                        "sticker_alt",
                        "sticker_pack_count",
                        // "File" is the standard Italian computing term, as in attachment_type_file.
                        "text_attachment_reader_title",
                        // "Password" is the standard Italian loan word.
                        "password",
                        // "chat" is a common loan word in Italian.
                        "archived_chats_count",
                        "chat_folder_chat_count",
                        // "Album" is spelled identically in Italian, and the
                        // counted-preview format is punctuation-only here.
                        "media_album",
                        "media_counted_format",
                        // Standard Italian file-type terms/loan words.
                        "attachment_type_audio",
                        "attachment_type_video",
                        "attachment_type_file",
                        // "Video" is also the established Italian event-card term.
                        "nostr_event_type_video",
                        // "Emoji" is the standard Italian loan word.
                        "group_image_source_emoji",
                        // "Audio" is the same word in this locale.
                        "download_audio",
                        // "Standard" is the same word in Italian.
                        "classical_badge",
                        // "Account" is the standard Italian loan word used across account labels.
                        "group_action_account_role",
                    ),
                "values-pt" to
                    setOf(
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                        // "Emoji" is the standard Portuguese loan word.
                        "group_image_source_emoji",
                        // "Downloads" is the standard Brazilian Portuguese folder name on Android.
                        "storage_document_destination_downloads",
                    ),
                "values-fi" to
                    setOf(
                        // "Video" and "Emoji" are the standard Finnish words.
                        "attachment_type_video",
                        "nostr_event_type_video",
                        "group_image_source_emoji",
                        // MLS "epoch" and the relay "Inbox" role keep their English terms in Finnish.
                        "epoch",
                        "relay_role_inbox",
                        "setup_review_role_inbox",
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                    ),
                "values-ru" to
                    setOf(
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                    ),
                "values-tr" to
                    setOf(
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                        // "Video" is the standard Turkish media-type term.
                        "attachment_type_video",
                        "nostr_event_type_video",
                        // "Emoji" is the standard Turkish loan word.
                        "group_image_source_emoji",
                    ),
            )
    }
}
