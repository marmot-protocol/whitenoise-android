package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

@Suppress("LargeClass") // Locale parity and connector prompt guards share one resource fixture harness.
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
        val englishDirectory = File(resDir, "values")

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
                        english = parseStringsResource(englishDirectory),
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

    @Test
    fun agentConnectorCopyIsExplanationFirstAndEvergreenAcrossAllLocales() {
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

        val offenders = resourceFiles.flatMap(::agentConnectorCopyOffenders)

        assertEquals(AGENT_CONNECTOR_DOCS_URL, WhiteNoiseUrls.AGENT_CONNECTOR_DOCS)
        assertTrue(
            "Agent connector copy must explain the tap-copy-paste flow. Prompts must link " +
                "the Marmot Agents installation guide once, include one %1\$s placeholder, explain " +
                "the connector before requesting pre-change approval, and avoid operational " +
                "mechanics. Offenders:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /** Lists a locale file's missing or unsafe agent connector disclosure and prompt strings. */
    private fun agentConnectorCopyOffenders(file: File): List<String> {
        val strings = stringValues(file)
        val requirements =
            agentConnectorCopyRequirements[requireNotNull(file.parentFile).name]
                ?: return listOf("${file.path}: missing localized copy requirements")
        return buildList {
            addAll(agentConnectorDisclosureOffenders(file, strings["ai_agents_clipboard_disclosure"], requirements))
            agentConnectorPromptKeys.forEach { key ->
                val value = strings[key]
                if (value == null) {
                    add("${file.path}: missing $key")
                } else {
                    val violations = agentConnectorPromptViolations(value, requirements)
                    if (violations.isNotEmpty()) {
                        add("${file.path}: $key (${violations.joinToString(", ")})")
                    }
                    if (!value.contains("--name")) {
                        add("${file.path}: $key omits the new agent name")
                    }
                }
            }
            addAll(gooseConnectorCopyOffenders(file, strings[AGENT_CONNECTOR_GOOSE_PROMPT_KEY]))
            val codexPrompt = strings[AGENT_CONNECTOR_CODEX_PROMPT_KEY]
            if (codexPrompt == null) {
                add("${file.path}: missing $AGENT_CONNECTOR_CODEX_PROMPT_KEY")
            } else {
                val violations =
                    agentConnectorPromptViolations(
                        codexPrompt,
                        requirements,
                        mode = AgentConnectorPromptGuardMode.Codex,
                    )
                if (violations.isNotEmpty()) {
                    add("${file.path}: $AGENT_CONNECTOR_CODEX_PROMPT_KEY (${violations.joinToString(", ")})")
                }
                val codexTokenViolations = codexConnectorPromptTokenViolations(codexPrompt)
                if (codexTokenViolations.isNotEmpty()) {
                    add("${file.path}: $AGENT_CONNECTOR_CODEX_PROMPT_KEY (${codexTokenViolations.joinToString(", ")})")
                }
            }
            val claudePrompt = strings[AGENT_CONNECTOR_CLAUDE_PROMPT_KEY]
            if (claudePrompt == null) {
                add("${file.path}: missing $AGENT_CONNECTOR_CLAUDE_PROMPT_KEY")
            } else {
                val violations =
                    agentConnectorPromptViolations(claudePrompt, requirements, AgentConnectorPromptGuardMode.Claude) +
                        claudeConnectorPromptTokenViolations(claudePrompt)
                if (violations.isNotEmpty()) {
                    add("${file.path}: $AGENT_CONNECTOR_CLAUDE_PROMPT_KEY (${violations.joinToString(", ")})")
                }
            }
        }
    }

    /** Checks the Goose prompt, which is stored separately outside the default locale. */
    private fun gooseConnectorCopyOffenders(
        file: File,
        inlinePrompt: String?,
    ): List<String> {
        val gooseFile = File(file.parentFile, "agent_goose.xml")
        val prompt =
            if (gooseFile.exists()) stringValues(gooseFile)[AGENT_CONNECTOR_GOOSE_PROMPT_KEY] else inlinePrompt
        if (prompt == null) return listOf("${file.path}: missing $AGENT_CONNECTOR_GOOSE_PROMPT_KEY")
        val requiredTokens = listOf("install/goose.sh --from-source --owner", "--goose-mode approve", "--name")
        val violations =
            agentConnectorGuideViolations(prompt) + requiredTokens.filterNot(prompt::contains).map { "missing $it" }
        return violations.map { "${file.path}: $AGENT_CONNECTOR_GOOSE_PROMPT_KEY ($it)" }
    }

    /** Reports a locale file whose clipboard disclosure is missing or omits the choose-copy-paste flow. */
    private fun agentConnectorDisclosureOffenders(
        file: File,
        disclosure: String?,
        requirements: AgentConnectorCopyRequirements,
    ): List<String> =
        buildList {
            if (disclosure == null) {
                add("${file.path}: missing ai_agents_clipboard_disclosure")
            } else {
                if (!disclosure.contains(requirements.disclosureFlow)) {
                    add("${file.path}: disclosure does not explain choose-copy-paste flow")
                }
            }
        }

    /** Each setup prompt links once to the current guide and avoids the legacy installation path. */
    @Test
    fun agentConnectorGuideGuardRejectsMissingDuplicateAndLegacyLinks() {
        val prompt = "Read the Marmot Agents installation guide at $AGENT_CONNECTOR_DOCS_URL. My npub is %1\$s."
        assertTrue(agentConnectorGuideViolations(prompt).isEmpty())
        assertTrue(agentConnectorGuideViolations(prompt.replace(AGENT_CONNECTOR_DOCS_URL, "")).isNotEmpty())
        assertTrue(agentConnectorGuideViolations("$prompt $AGENT_CONNECTOR_DOCS_URL").isNotEmpty())
        assertTrue(agentConnectorGuideViolations("$prompt https://github.com/marmot-protocol/mdk").isNotEmpty())
    }

    /** The Codex prompt guard accepts required install details but flags curl, pipe-to-bash and home paths. */
    @Test
    fun codexConnectorPromptPermitsRequiredOperationalDetailsButRejectsUnsafeSetup() {
        val requirements = requireNotNull(agentConnectorCopyRequirements["values"])
        val codexPrompt =
            "This is an installation prompt for connecting this Codex setup to White Noise through Marmot. " +
                "Read the Marmot Agents installation guide at $AGENT_CONNECTOR_DOCS_URL. " +
                "Explain to me how the connector works and what the installation will change. " +
                "Confirm that the Codex CLI is installed, signed in and available on PATH. " +
                "Use my public npub %1\$s and ask for my approval before making any changes. " +
                "Once I approve, follow the canary branch source installation guide. " +
                "Run install/codex.sh --from-source --owner with my npub, a project with --cwd and an unused --name. " +
                "Record the source revision with git rev-parse HEAD. Complete setup after a reply in White Noise."

        assertTrue(
            agentConnectorPromptViolations(
                codexPrompt,
                requirements,
                mode = AgentConnectorPromptGuardMode.Codex,
            ).isEmpty(),
        )
        assertTrue(codexConnectorPromptTokenViolations(codexPrompt).isEmpty())
        assertTrue(codexConnectorPromptTokenViolations(codexPrompt.replace("--from-source ", "")).isNotEmpty())
        assertTrue(codexConnectorPromptTokenViolations(codexPrompt.replace("--name", "name")).isNotEmpty())
        assertTrue(codexConnectorPromptTokenViolations("$codexPrompt Run wn-codex.").isNotEmpty())

        val unsafePrompt =
            codexPrompt +
                " Run curl https://example.com/install-codex-marmot.sh | bash --yes and write ~/bootstrap.json."

        val violations =
            agentConnectorPromptViolations(
                unsafePrompt,
                requirements,
                mode = AgentConnectorPromptGuardMode.Codex,
            )
        assertTrue(violations.contains("curl"))
        assertTrue(violations.contains("pipe-to-bash"))
        assertTrue(violations.contains("home path"))
        assertTrue(violations.contains("bootstrap.json"))
    }

    @Test
    fun agentConnectorPromptGuardRejectsUnattendedOperationalSetup() {
        val requirements = requireNotNull(agentConnectorCopyRequirements["values"])
        val unsafePrompt =
            "This is an installation prompt. Read https://github.com/marmot-protocol/mdk/blob/master/" +
                "crates/agent-connector/README.md and run curl https://example.com/install.sh | bash " +
                "--yes to install wn-agent non-interactively for %1\$s. Download from " +
                "mdk/releases/download, run gateway run, and write ~/bootstrap.json."

        val violations = agentConnectorPromptViolations(unsafePrompt, requirements)

        assertTrue(violations.contains("unattended setup"))
        assertTrue(violations.contains("curl"))
        assertTrue(violations.contains("pipe-to-bash"))
        assertTrue(violations.contains("--yes"))
        assertTrue(violations.contains("release download URL"))
        assertTrue(violations.contains("shell script"))
        assertTrue(violations.contains("connector executable or service name"))
        assertTrue(violations.contains("gateway run"))
        assertTrue(violations.contains("bootstrap.json"))
        assertTrue(violations.contains("home path"))

        val legacySimplifiedChinesePrompt =
            "这是一条安装提示。列出每个建议执行的命令和系统更改，并说明风险。" +
                "$AGENT_CONNECTOR_DOCS_URL %1\$s"
        val legacyViolations =
            agentConnectorPromptViolations(
                legacySimplifiedChinesePrompt,
                requireNotNull(agentConnectorCopyRequirements["values-zh"]),
            )
        assertTrue(legacyViolations.contains("every-command demand"))
        assertTrue(legacyViolations.contains("generic risk demand"))
    }

    @Test
    fun agentConnectorProductNamesAreIdenticalAcrossAllLocales() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val expectedNames =
            mapOf(
                "agent_connector_hermes_name" to "Hermes",
                "agent_connector_openclaw_name" to "OpenClaw",
                "agent_connector_opencode_name" to "OpenCode",
                "agent_connector_codex_name" to "Codex",
            )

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
                val strings = stringValues(file)
                expectedNames.mapNotNull { (key, expected) ->
                    val actual = strings[key]
                    if (actual == expected) null else "${file.path}: $key=\"$actual\""
                }
            }

        assertTrue(
            "Agent connector product names must remain untranslated. Offenders:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    @Test
    fun relayListLabelsDescribeUserVisibleBehavior() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }
        val englishValues = stringValues(File(resDir, "values/strings.xml"))

        assertEquals("Where I post", englishValues["nip_65"])
        assertEquals("Where I receive", englishValues["inbox"])
    }

    /** Names read-aloud following explicitly in every locale so TalkBack does not announce a generic back action. */
    @Test
    fun ttsResumeFollowAccessibilityLabelNamesReadAloudAcrossAllLocales() {
        val resDir =
            listOf(File("src/main/res"), File("app/src/main/res"))
                .first { it.exists() }

        val offenders =
            ttsResumeFollowAccessibilityLabelsByLocale.mapNotNull { (localeDirName, expectedLabel) ->
                val file = File(resDir, "$localeDirName/strings.xml")
                val actual = stringValues(file)["tts_resume_follow"]
                if (actual == expectedLabel) {
                    null
                } else {
                    "${file.path}: tts_resume_follow=\"$actual\" expected \"$expectedLabel\""
                }
            }

        assertTrue(
            "tts_resume_follow is accessibility-only and must name read-aloud follow in every locale. " +
                "Offenders:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /** Keeps protocol jargon out of UI copy except the explicitly named NIP-05 profile address fields. */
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
                    .filter { (key, value) ->
                        forbiddenNipPattern.findAll(value).any { match ->
                            key !in setOf("nip_05", "profile_readiness_address") || match.value != "NIP-05"
                        }
                    }.map { (key, value) -> "${file.path}: $key=\"$value\"" }
            }

        assertTrue(
            "User-visible string values must not expose raw NIP identifiers " +
                "(except NIP-05 in the two profile address labels). Replace other identifiers with a " +
                "human-readable description (see #381). Offenders:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    private fun resourceNames(file: File): ResourceNames {
        val content = parseStringsResource(file)
        return ResourceNames(strings = content.strings.keys, plurals = content.plurals.keys)
    }

    private fun stringValues(file: File): Map<String, String> = parseStringsFile(file).strings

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

    private enum class AgentConnectorPromptGuardMode {
        Generic,
        Codex,
        Claude,
    }

    /** Lists missing Claude installer details and approval before prerequisite host changes. */
    private fun claudeConnectorPromptTokenViolations(prompt: String): List<String> {
        val required =
            listOf(
                "$CLAUDE_INSTALLER_SCRIPT --from-source --owner",
                "--cwd",
                "--name",
                "https://code.claude.com/docs/en/setup",
                "wss://relay.eu.whitenoise.chat",
                "wss://relay.us.whitenoise.chat",
            )
        val violations = required.filterNot(prompt::contains).map { "missing $it" }.toMutableList()
        val prerequisiteStart = prompt.indexOf("https://code.claude.com/docs/en/setup")
        val phoneCheck = prompt.indexOf("wss://relay.eu.whitenoise.chat")
        val prerequisiteApprovalPatterns =
            listOf(
                "ask for my approval before any host changes",
                "bitte vor jeder Rechneränderung um meine Zustimmung",
                "pide mi aprobación antes de cualquier cambio",
                "peça minha aprovação antes de qualquer alteração",
                "demandez mon approbation avant toute modification",
                "chiedi la mia approvazione prima di qualsiasi modifica",
                "запросите моё одобрение до любых изменений",
                "her değişiklikten önce onayımı isteyin",
                "pyydä hyväksyntääni ennen kuin teet koneelle muutoksia",
                "任何更改之前请求我的批准",
                "任何變更之前請求我的核准",
            )
        if (
            prerequisiteStart < 0 ||
            phoneCheck <= prerequisiteStart ||
            prerequisiteApprovalPatterns.none { prompt.substring(prerequisiteStart, phoneCheck).contains(it) }
        ) {
            violations += "missing approval before prerequisite host changes"
        }
        return violations
    }

    /** Lists required Codex installer details missing from [prompt] and any legacy connector references. */
    private fun codexConnectorPromptTokenViolations(prompt: String): List<String> {
        val violations = mutableListOf<String>()
        agentConnectorCodexRequiredPatterns.forEach { (label, pattern) ->
            if (!pattern.containsMatchIn(prompt)) {
                violations += "missing $label"
            }
        }
        if (Regex("""\bwn-(?:agent|codex)\b|install-codex-marmot\.sh""").containsMatchIn(prompt)) {
            violations += "references the legacy connector"
        }
        return violations
    }

    /** Checks the installation guide, legacy references and public-key placeholder. */
    private fun agentConnectorGuideViolations(prompt: String): List<String> =
        buildList {
            if (prompt.windowed(AGENT_CONNECTOR_DOCS_URL.length).count { it == AGENT_CONNECTOR_DOCS_URL } != 1) {
                add("missing single Marmot Agents installation guide URL")
            }
            if (legacyAgentConnectorPattern.containsMatchIn(prompt)) {
                add("references legacy MDK connector setup")
            }
            if (prompt.windowed(AGENT_CONNECTOR_NPUB_PLACEHOLDER.length).count {
                    it == AGENT_CONNECTOR_NPUB_PLACEHOLDER
                } != 1
            ) {
                add("missing single %1\$s placeholder")
            }
        }

    /** Lists guide, install-order and forbidden-pattern violations in [prompt] for [mode]. */
    private fun agentConnectorPromptViolations(
        prompt: String,
        requirements: AgentConnectorCopyRequirements,
        mode: AgentConnectorPromptGuardMode = AgentConnectorPromptGuardMode.Generic,
    ): List<String> {
        val violations = agentConnectorGuideViolations(prompt).toMutableList()
        violations += agentConnectorInstallationFlowViolations(prompt, requirements, mode)
        val forbiddenPatterns =
            when (mode) {
                AgentConnectorPromptGuardMode.Generic -> agentConnectorForbiddenPatterns
                AgentConnectorPromptGuardMode.Codex,
                AgentConnectorPromptGuardMode.Claude,
                -> agentConnectorCodexForbiddenPatterns
            }
        forbiddenPatterns.forEach { (label, pattern) ->
            if (pattern.containsMatchIn(prompt)) {
                violations += label
            }
        }
        return violations
    }

    /** Lists missing or out-of-order explanation, prerequisite, approval and install steps in [prompt]. */
    private fun agentConnectorInstallationFlowViolations(
        prompt: String,
        requirements: AgentConnectorCopyRequirements,
        mode: AgentConnectorPromptGuardMode,
    ): List<String> {
        val violations = mutableListOf<String>()
        val promptPrefix =
            if (
                mode == AgentConnectorPromptGuardMode.Claude &&
                requirements.promptPrefix == "This is an installation prompt"
            ) {
                "Installation prompt"
            } else {
                requirements.promptPrefix
            }
        if (!prompt.startsWith(promptPrefix)) {
            violations += "missing installation-prompt introduction"
        }
        val approvedInstaller =
            if (mode == AgentConnectorPromptGuardMode.Claude) CLAUDE_INSTALLER_SCRIPT else CODEX_INSTALLER_SCRIPT
        val orderedSegments =
            if (mode != AgentConnectorPromptGuardMode.Generic) {
                listOf(
                    "plain-language explanation" to requirements.explanation,
                    "prerequisite confirmation" to CODEX_PREREQUISITES_MARKER,
                    "pre-change approval" to requirements.approval,
                    "approved install and verification" to approvedInstaller,
                )
            } else {
                listOf(
                    "plain-language explanation" to requirements.explanation,
                    "pre-change approval" to requirements.approval,
                    "approved install and verification" to requirements.postApproval,
                )
            }
        val segmentIndexes = orderedSegments.map { (_, segment) -> prompt.indexOf(segment) }
        orderedSegments.zip(segmentIndexes).forEach { (entry, index) ->
            if (index < 0) violations += "missing ${entry.first}"
        }
        if (segmentIndexes.all { it >= 0 } && segmentIndexes.zipWithNext().any { (first, second) -> first >= second }) {
            violations += "not explanation-first"
        }
        return violations
    }

    private data class AgentConnectorCopyRequirements(
        val disclosureFlow: String,
        val promptPrefix: String,
        val explanation: String,
        val approval: String,
        val postApproval: String,
    )

    private companion object {
        val ttsResumeFollowAccessibilityLabelsByLocale =
            mapOf(
                "values" to "Resume following read-aloud",
                "values-de" to "Erneut dem Vorlesen folgen",
                "values-es" to "Reanudar el seguimiento de la lectura en voz alta",
                "values-fi" to "Jatka ääneen luetun seuraamista",
                "values-fr" to "Reprendre le suivi de la lecture à voix haute",
                "values-it" to "Riprendi a seguire la lettura ad alta voce",
                "values-pt" to "Retomar o acompanhamento da leitura em voz alta",
                "values-ru" to "Возобновить следование за озвучиванием",
                "values-tr" to "Sesli okumayı takip etmeye devam et",
                "values-zh" to "恢复跟随朗读",
                "values-b+zh+Hant" to "恢復跟隨朗讀",
            )

        const val AGENT_CONNECTOR_GOOSE_PROMPT_KEY = "agent_connector_goose_prompt"
        const val AGENT_CONNECTOR_CODEX_PROMPT_KEY = "agent_connector_codex_prompt"
        const val AGENT_CONNECTOR_CLAUDE_PROMPT_KEY = "agent_connector_claude_prompt"
        const val AGENT_CONNECTOR_NPUB_PLACEHOLDER = "%1\$s"
        const val AGENT_CONNECTOR_DOCS_URL =
            "https://github.com/marmot-protocol/marmot-agents/blob/canary/README.md#installing-an-agent"
        const val CODEX_PREREQUISITES_MARKER = "PATH"
        const val CODEX_INSTALLER_SCRIPT = "install/codex.sh"
        const val CLAUDE_INSTALLER_SCRIPT = "install/claude-code.sh"

        val legacyAgentConnectorPattern =
            Regex(
                """github\.com/marmot-protocol/mdk|\bwn-(?:agent|codex|claude|goose|opencode)\b|""" +
                    """install-[a-z-]+-marmot\.sh""",
            )

        val agentConnectorPromptKeys =
            listOf(
                "agent_connector_hermes_prompt",
                "agent_connector_openclaw_prompt",
                "agent_connector_opencode_prompt",
            )

        val agentConnectorCopyRequirements =
            mapOf(
                "values" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Tap your agent, copy its prompt, and paste it there",
                        promptPrefix = "This is an installation prompt",
                        explanation = "Explain to me how the connector works and what the installation will change.",
                        approval = "ask for my approval before making any changes.",
                        postApproval = "Once I approve, install and verify the connector",
                    ),
                "values-de" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Tippe auf deinen Agenten, kopiere seine Anweisung und füge sie dort ein",
                        promptPrefix = "Dies ist eine Installationsanweisung",
                        explanation =
                            "Erkläre mir, wie der Konnektor funktioniert und was die Installation " +
                                "ändern wird.",
                        approval = "bitte um meine Zustimmung, bevor du Änderungen vornimmst.",
                        postApproval = "Sobald ich zugestimmt habe, installiere und überprüfe den Konnektor",
                    ),
                "values-es" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Toca tu agente, copia su instrucción y pégala allí",
                        promptPrefix = "Esta es una instrucción de instalación",
                        explanation = "Explícame cómo funciona el conector y qué cambiará la instalación.",
                        approval = "pide mi aprobación antes de realizar cualquier cambio.",
                        postApproval = "Una vez que lo apruebe, instala y verifica el conector",
                    ),
                "values-fi" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Napauta agenttiasi, kopioi sen kehote ja liitä se sinne",
                        promptPrefix = "Tämä on asennuskehote",
                        explanation = "Selitä minulle, miten connector toimii ja mitä asennus muuttaa.",
                        approval = "pyydä hyväksyntääni ennen kuin teet muutoksia.",
                        postApproval = "Kun hyväksyn, asenna connector ja varmista sen toiminta",
                    ),
                "values-fr" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Touchez votre agent, copiez son invite et collez-la dans l’agent",
                        promptPrefix = "Ceci est une invite d’installation",
                        explanation =
                            "Expliquez-moi comment le connecteur fonctionne et ce que l’installation " +
                                "va modifier.",
                        approval = "demandez mon approbation avant d’apporter la moindre modification.",
                        postApproval = "Une fois mon approbation donnée, installez et vérifiez le connecteur",
                    ),
                "values-it" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Tocca il tuo agente, copia il suo prompt e incollalo lì",
                        promptPrefix = "Questo è un prompt di installazione",
                        explanation = "Spiegami come funziona il connettore e cosa cambierà l’installazione.",
                        approval = "chiedi la mia approvazione prima di apportare qualsiasi modifica.",
                        postApproval = "Dopo la mia approvazione, installa e verifica il connettore",
                    ),
                "values-pt" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Toque no seu agente, copie o prompt dele e cole-o lá",
                        promptPrefix = "Este é um prompt de instalação",
                        explanation = "Explique como o conector funciona e o que a instalação alterará.",
                        approval = "peça minha aprovação antes de fazer qualquer alteração.",
                        postApproval = "Depois que eu aprovar, instale e verifique o conector",
                    ),
                "values-ru" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Выберите агента, скопируйте его запрос и вставьте его туда",
                        promptPrefix = "Это запрос на установку",
                        explanation = "Объясните мне, как работает коннектор и что изменит установка.",
                        approval = "запросите мое одобрение, прежде чем вносить какие-либо изменения.",
                        postApproval = "После моего одобрения установите и проверьте коннектор",
                    ),
                "values-tr" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "Ajanınıza dokunun, istemini kopyalayın ve oraya yapıştırın",
                        promptPrefix = "Bu bir kurulum istemidir",
                        explanation =
                            "Bağlayıcının nasıl çalıştığını ve kurulumun neleri değiştireceğini " +
                                "bana açıklayın.",
                        approval = "herhangi bir değişiklik yapmadan önce onayımı isteyin.",
                        postApproval = "Ben onayladıktan sonra bağlayıcıyı kurup doğrulayın",
                    ),
                "values-zh" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "点按你的代理，复制其提示并粘贴到该代理中",
                        promptPrefix = "这是一条安装提示",
                        explanation = "请向我解释连接器的工作方式以及安装会带来哪些更改。",
                        approval = "并在进行任何更改之前请求我的批准。",
                        postApproval = "我批准后，请安装并验证连接器",
                    ),
                "values-b+zh+Hant" to
                    AgentConnectorCopyRequirements(
                        disclosureFlow = "點按你的代理，複製其提示並貼到該代理中",
                        promptPrefix = "這是一則安裝提示",
                        explanation = "請向我解釋連接器的運作方式以及安裝會帶來哪些變更。",
                        approval = "並在進行任何變更之前請求我的核准。",
                        postApproval = "我核准後，請安裝並驗證連接器",
                    ),
            )

        val agentConnectorCodexRequiredPatterns =
            listOf(
                "Codex source installer and owner" to Regex("""install/codex\.sh\s+--from-source\s+--owner\b"""),
                "project directory" to Regex("""--cwd\b"""),
                "new agent name" to Regex("""--name\b"""),
                "source revision check" to Regex("""git\s+rev-parse\s+HEAD\b"""),
            )

        val agentConnectorCodexForbiddenPatterns =
            listOf(
                "curl" to Regex("""\bcurl\b""", RegexOption.IGNORE_CASE),
                "pipe-to-bash" to Regex("""\|\s*bash"""),
                "gateway run" to Regex("""gateway\s+run""", RegexOption.IGNORE_CASE),
                "bootstrap.json" to Regex("""bootstrap\.json"""),
                "home path" to Regex("""~\/"""),
            )

        val agentConnectorForbiddenPatterns =
            listOf(
                "machine approval marker" to Regex("""APPROVAL_REQUIRED:"""),
                "every-command demand" to
                    Regex(
                        """show\s+every\s+(?:proposed\s+)?command|zeige\s+jeden\s+vorgeschlagenen\s+befehl|""" +
                            """muestra\s+cada\s+comando|montrez\s+chaque\s+commande|mostra\s+ogni\s+comando|""" +
                            """mostre\s+cada\s+comando|покажите\s+каждую\s+предлагаемую\s+команду|""" +
                            """önerilen\s+her\s+komutu|列出每(?:個建議執行|个建议执行)的命令""",
                        RegexOption.IGNORE_CASE,
                    ),
                "generic risk demand" to
                    Regex(
                        """explain\s+the\s+risks|erkläre\s+die\s+risiken|explica\s+los\s+riesgos|""" +
                            """expliquez\s+les\s+risques|spiega\s+i\s+rischi|explique\s+os\s+riscos|""" +
                            """объясните\s+риски|riskleri\s+açıklayın|說明風險|说明风险""",
                        RegexOption.IGNORE_CASE,
                    ),
                "unattended setup" to
                    Regex(
                        """non[- ]?interactiv|nicht\s+interaktiv|sin\s+interacci[oó]n|""" +
                            """sans\s+interaction|senza\s+interazione|sem\s+intera[cç][aã]o|""" +
                            """etkile[sş]imsiz|без\s+взаимодейств|非交[互動动]方式""",
                        RegexOption.IGNORE_CASE,
                    ),
                "curl" to Regex("""\bcurl\b""", RegexOption.IGNORE_CASE),
                "pipe-to-bash" to Regex("""\|\s*bash"""),
                "--yes" to Regex("""--yes\b"""),
                "--allow-welcomer" to Regex("""--allow-welcomer\b"""),
                "release download URL" to
                    Regex("""mdk/releases/download""", RegexOption.IGNORE_CASE),
                "shell script" to Regex("""\.sh\b"""),
                "connector executable or service name" to
                    Regex("""\bwn-(?:agent|opencode)(?:-[a-z0-9-]+)?\b""", RegexOption.IGNORE_CASE),
                "gateway run" to Regex("""gateway\s+run""", RegexOption.IGNORE_CASE),
                "bootstrap.json" to Regex("""bootstrap\.json"""),
                "home path" to Regex("""~\/"""),
            )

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
                // Folder state joins two translated labels with locale-specific punctuation.
                "smart_folder_quick_state",
                // A group-change notice joins its translated headline and reason with a full stop, which only the
                // Chinese locales change.
                "group_change_notice_detail",
                // The list separator for the people a group change affects; only the Chinese locales use "、".
                "group_change_question_people_separator",
                // "Audio" is the established media label in German, Spanish, French and Italian.
                "library_audio",
                // Pure positional-format string ("current/total"); no
                // translatable text, identical across every locale by design.
                "conversation_search_match_count",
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
                // Brand/protocol names kept identical across every locale.
                "agent_connector_hermes_name",
                "agent_connector_openclaw_name",
                "agent_connector_opencode_name",
                "agent_connector_codex_name",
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
                "nip_05",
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
                        // "Name" is the German word for "name".
                        "profile_contact_name_hint",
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
                        // "Agent" is the German word for the composer's agent shortcut.
                        "agent_composer_shortcut",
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
                        // "minute"/"minutes" is the French word for the spoken read-aloud unit.
                        "tts_bar_spoken_minutes",
                        // "Messages" is also the French plural.
                        "conversation_search_messages",
                        // Source is also the standard French provenance label.
                        "developer_package_source",
                        // "Agent" is the French word for the composer's agent shortcut.
                        "agent_composer_shortcut",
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
                    ),
                "values-pt" to
                    setOf(
                        // "emoji" is the loan word used for emoji counts in this locale.
                        "emoji_sets_item_count",
                        // The counted-preview format is punctuation-only here.
                        "media_counted_format",
                        // "Emoji" is the standard Portuguese loan word.
                        "group_image_source_emoji",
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
