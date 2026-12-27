package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.functionBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Invariant gate: the Offline Translator language catalog matches every reviewed engine release's bundled
 * index, pinned offline in `translation/offline-translator-catalogs.json`, and every picker, saved
 * choice and request check reads that one catalog instead of a hand-picked list or a tag-shaped regex.
 */
class OfflineTranslatorLanguageCatalogCoverageTest {
    private val fixture = UpstreamFixture.load()

    /** Every catalog snapshot pins an accepted release to a tag, commit, file path and blob. */
    @Test
    fun fixtureProvenanceCoversExactlyTheReviewedReleases() {
        assertEquals("https://github.com/DavidVentura/offline-translator", fixture.upstream)
        assertEquals(listOf("0.8.3", "0.8.4", "0.8.5", "0.8.6", "0.8.7"), fixture.releases.map { it.version })
        for (release in fixture.releases) {
            assertTrue(OfflineTranslatorVersion.parseSupported(release.version) != null)
            assertEquals("v${release.version}", release.tag)
            assertTrue(release.path.matches(INDEX_PATH))
            assertTrue(release.commit.matches(GIT_OBJECT))
            assertTrue(release.blob.matches(GIT_OBJECT))
        }
    }

    /** Each release lists the same codes, in the same directions, as the catalog serves for that release. */
    @Test
    fun catalogMatchesEveryReviewedUpstreamBundle() {
        val catalog = OfflineTranslatorLanguageCatalog
        for (release in fixture.releases) {
            val expected = release.capabilities()
            val actual =
                catalog.languages
                    .associate { (code) ->
                        code to (
                            (catalog.requestFailure(release.version, code, "en") == null) to
                                (catalog.requestFailure(release.version, "en", code) == null)
                        )
                    }.filterValues { (source, target) -> source || target }
            assertEquals("directions in ${release.tag}", expected, actual)
        }
        val everyRelease = fixture.releases.flatMap { it.capabilities().keys }.toSet()
        assertEquals(everyRelease, catalog.sources.toSet())
        val targets =
            fixture.releases.flatMap { release -> release.capabilities().filterValues { it.second }.keys }.toSet()
        assertEquals(targets, catalog.targets.toSet())
    }

    /** Version differences are explicit: Georgian is new in 0.8.4, and Slovak exists in every release. */
    @Test
    fun versionDifferencesFollowTheReleaseThatListsTheCode() {
        val catalog = OfflineTranslatorLanguageCatalog
        assertEquals(TranslationFailure.ENGINE_UPDATE_REQUIRED, catalog.requestFailure("0.8.3", "en", "ka"))
        assertEquals(null, catalog.requestFailure("0.8.4", "en", "ka"))
        for (version in fixture.releases.map { it.version }) {
            assertEquals(null, catalog.requestFailure(version, "en", "sk"))
        }
        assertEquals(TranslationFailure.INCOMPATIBLE_ENGINE, catalog.requestFailure("0.8.2", "en", "sk"))
    }

    /** Later patches and major releases inherit the known directions without accepting unknown codes. */
    @Test
    fun newerVersionsInheritKnownLanguageDirections() {
        val catalog = OfflineTranslatorLanguageCatalog
        for (version in listOf("0.8.8", "0.8.10", "0.9.0", "1.0.0", "1.0.0+arm64")) {
            assertEquals(null, catalog.requestFailure(version, "af", "ur"))
            assertEquals(TranslationFailure.INVALID_REQUEST, catalog.requestFailure(version, "en", "nn"))
            assertEquals(TranslationFailure.INVALID_REQUEST, catalog.requestFailure(version, "en", "zz"))
        }
    }

    /** Engine codes stay separate from display tags, and every label in English is distinct. */
    @Test
    fun engineCodesStaySeparateFromDisplayTags() {
        val catalog = OfflineTranslatorLanguageCatalog
        for (language in catalog.languages) {
            assertEquals(language.displayTag, Locale.forLanguageTag(language.displayTag).toLanguageTag())
        }
        assertEquals("zh-Hant", catalog.languages.single { it.code == "zh_hant" }.displayTag)
        assertFalse(catalog.supportsTarget("zh-Hant"))
        val labels = catalog.languages.map { catalog.label(it.code, Locale.ENGLISH) }
        assertEquals(labels.size, labels.toSet().size)
        assertNotEquals(catalog.label("zh", Locale.ENGLISH), catalog.label("zh_hant", Locale.ENGLISH))
        val norwegian = listOf("no", "nb", "nn").map { catalog.label(it, Locale.ENGLISH) }
        assertEquals(3, norwegian.toSet().size)
        assertEquals("Slovak", catalog.label("sk", Locale.ENGLISH))
    }

    /** A device language becomes the engine code it names, or nothing when the engine cannot translate into it. */
    @Test
    fun deviceLanguageMapsToItsEngineTarget() {
        val expected =
            mapOf(
                "zh-TW" to "zh_hant",
                "zh-Hant-HK" to "zh_hant",
                "zh-CN" to "zh",
                "iw" to "he",
                "fil-PH" to "tl",
                "nb-NO" to "nb",
                "pt-BR" to "pt",
                "en-US" to "en",
                "mr" to "mr",
                "nn" to null,
                "tlh" to null,
            )
        for ((tag, target) in expected) {
            assertEquals(tag, target, OfflineTranslatorLanguageCatalog.targetFor(Locale.forLanguageTag(tag)))
        }
    }

    /** The default follows the device language when it works with the existing default-target policy. */
    @Test
    fun systemTargetFollowsTheDeviceLanguage() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("de-AT"))
            assertEquals("de", OfflineTranslatorLanguageCatalog.systemTarget())
            for (tag in listOf("af-ZA", "be-BY", "mr-IN", "ur-PK", "nn-NO")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals("en", OfflineTranslatorLanguageCatalog.systemTarget())
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    /** Manual translation keeps supported target codes and uses the device target when the choice is unusable. */
    @Test
    fun manualRequestUsesTheCatalogTargetPolicy() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("de-AT"))
            val source = TranslationSource("message", "original", "fr", revision = "edit", incomingRecordedAt = 42uL)
            for (target in OfflineTranslatorLanguageCatalog.targets) {
                val supported = source.copy(target = target)
                assertEquals(supported, supported.manualRequestSource())
            }
            for (target in listOf("", "zz")) {
                assertEquals(source.copy(target = "de"), source.copy(target = target).manualRequestSource())
            }
        } finally {
            Locale.setDefault(original)
        }
    }

    /** Pickers, preferences and both request checks read the catalog; no file keeps its own language list. */
    @Test
    fun pickersAndValidationShareTheCatalog() {
        val settings = source("TranslationSettings.kt")
        val choices = settings.functionBody("rememberTranslationLanguageChoices")
        assertTrue("catalog.sources" in choices && "catalog.targets" in choices)
        assertTrue("rememberTranslationLanguageChoices(" in settings.functionBody("TranslationLanguagePicker"))
        assertTrue(
            "OfflineTranslatorLanguageCatalog.requestFailure(" in
                source("BoundTranslatorRequest.kt").functionBody("translateOnBoundTranslator"),
        )
        assertTrue(
            "OfflineTranslatorLanguageCatalog.supportsRequest(" in
                source("TranslationEngine.kt").functionBody("validateTranslationInput"),
        )
        val controls = source("MessageTranslationControls.kt")
        val manual = controls.functionBody("ConversationTranslationSession.translateMessage")
        assertTrue("source.manualRequestSource()" in manual)
        val fallback = controls.functionBody("rememberMessageTranslationSource")
        assertTrue("defaultSource?.manualRequestSource()" in fallback)
        val automatic = source("MessageTranslationSources.kt").functionBody("AutomaticTranslationEffect")
        assertTrue("OfflineTranslatorLanguageCatalog.supportsTarget(" in automatic)
        val scoped = source("TranslationScopedSettings.kt")
        val writer = scoped.functionBody("WhiteNoiseAppState.updateTranslationTarget")
        assertTrue("OfflineTranslatorLanguageCatalog.supportsTarget(" in writer)
        val reader = scoped.substringAfter("internal fun usableTarget(", missingDelimiterValue = "")
        assertTrue("OfflineTranslatorLanguageCatalog::supportsTarget" in reader)
        val discovery = source("TranslationEngineDiscovery.kt").functionBody("validateTranslatorPackage")
        assertTrue("OfflineTranslatorVersion.parseSupported(" in discovery)
        assertNoPrivateLanguageLists()
    }

    /** Only the catalog may spell out language codes or versions, and no tag-shaped validator may return. */
    private fun assertNoPrivateLanguageLists() {
        val codeList = Regex("""(?:listOf|setOf|arrayOf)\(\s*"[a-z]{2}"\s*,""")
        val version = Regex(""""0\.8\.\d"""")
        for (file in translationSources().filter { it.name != "OfflineTranslatorLanguageCatalog.kt" }) {
            val text = file.readText()
            assertFalse("${file.name} keeps its own language list", codeList.containsMatchIn(text))
            assertFalse("${file.name} validates codes by shape", "Regex(\"[a-z]" in text)
            val allowsZapstoreRecord = file.name == "OfflineTranslatorAcquisition.kt"
            assertTrue("${file.name} names an engine version", allowsZapstoreRecord || !version.containsMatchIn(text))
        }
    }

    /** Reads a production translation source from either Gradle's module directory or the repository root. */
    private fun source(name: String): String = translationSources().single { it.name == name }.readText()

    /** Lists the production translation adapter sources. */
    private fun translationSources(): List<File> =
        listOf(File(SOURCE_DIRECTORY), File("app/$SOURCE_DIRECTORY"))
            .first { it.isDirectory }
            .listFiles { file -> file.extension == "kt" }
            .orEmpty()
            .toList()

    /** The pinned upstream catalogs, parsed with the same derivation the fixture describes. */
    private class UpstreamFixture(
        val upstream: String,
        val releases: List<Release>,
    ) {
        class Release(
            val version: String,
            val tag: String,
            val commit: String,
            val path: String,
            val blob: String,
            val models: Map<String, Set<String>>,
        ) {
            /** Source and target capability per code: English pivots, so `x-en` and `en-x` models decide them. */
            fun capabilities(): Map<String, Pair<Boolean, Boolean>> =
                models.mapValues { (code, ids) ->
                    if (code == "en") {
                        ids.any { it.startsWith("translate-en-") } to ids.any { it.endsWith("-en") }
                    } else {
                        ("translate-$code-en" in ids) to ("translate-en-$code" in ids)
                    }
                }
        }

        companion object {
            /** Parses the checked-in fixture, so the gate never needs the network. */
            fun load(): UpstreamFixture {
                val stream =
                    checkNotNull(UpstreamFixture::class.java.getResourceAsStream(FIXTURE)) { "Missing $FIXTURE" }
                val json = JSONObject(stream.bufferedReader().use { it.readText() })
                val versions = json.getJSONArray("versions")
                val releases =
                    (0 until versions.length()).map { index ->
                        val release = versions.getJSONObject(index)
                        val languages = release.getJSONObject("languages")
                        Release(
                            version = release.getString("version"),
                            tag = release.getString("tag"),
                            commit = release.getString("commit"),
                            path = release.getString("path"),
                            blob = release.getString("blob"),
                            models =
                                languages.keys().asSequence().associateWith { code ->
                                    val ids = languages.getJSONArray(code)
                                    (0 until ids.length()).map(ids::getString).toSet()
                                },
                        )
                    }
                return UpstreamFixture(json.getString("upstream"), releases)
            }
        }
    }

    private companion object {
        const val FIXTURE = "/translation/offline-translator-catalogs.json"
        const val SOURCE_DIRECTORY = "src/main/java/dev/ipf/whitenoise/android/translation"
        val GIT_OBJECT = Regex("[0-9a-f]{40}")
        val INDEX_PATH = Regex("app/src/main/assets/index_v[0-9]+\\.json")
    }
}
