package dev.ipf.whitenoise.android.translation

import java.text.Collator
import java.util.Locale

/**
 * One language of Offline Translator's bundled catalog. [code] is the engine identifier and reaches Binder
 * unchanged — `zh_hant` is not a BCP 47 tag — while [displayTag] only names it. The engine pivots through
 * English. [sourceSince] and [targetSince] are the first releases with a model in each direction.
 * A null [targetSince] means source-only. The catalog does not track downloaded packs.
 */
internal data class OfflineTranslatorLanguage(
    val code: String,
    val displayTag: String,
    val sourceSince: OfflineTranslatorVersion,
    val targetSince: OfflineTranslatorVersion?,
)

/** Numeric ordering for stable publisher releases, including multi-digit patches. */
internal data class OfflineTranslatorVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<OfflineTranslatorVersion> {
    override fun compareTo(other: OfflineTranslatorVersion): Int =
        compareValuesBy(
            this,
            other,
            { it.major },
            { it.minor },
            { it.patch },
        )

    companion object {
        val minimum = OfflineTranslatorVersion(0, 8, 3)
        private val stableRelease = Regex("""([0-9]+)\.([0-9]+)\.([0-9]+)(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""")

        /** Parse a stable release at or above the minimum supported version. */
        fun parseSupported(version: String?): OfflineTranslatorVersion? {
            val (major, minor, patch) = version?.let(stableRelease::matchEntire)?.destructured ?: return null
            val majorNumber = major.toIntOrNull()
            val minorNumber = minor.toIntOrNull()
            val patchNumber = patch.toIntOrNull()
            return if (majorNumber == null || minorNumber == null || patchNumber == null) {
                null
            } else {
                OfflineTranslatorVersion(majorNumber, minorNumber, patchNumber).takeIf { it >= minimum }
            }
        }
    }
}

/** Picker codes from the reviewed engine catalog, sorted by [label] for the current display locale. */
internal class TranslationLanguageChoices(
    val codes: List<String>,
    val label: (String) -> String,
)

/**
 * The language directions verified against the bundled indexes in the test fixture
 * `translation/offline-translator-catalogs.json`. Newer compatible releases inherit those directions.
 * Every picker, saved choice and request check reads this catalog.
 * The engine matches codes exactly and substitutes its own default for an unknown target, so no other code
 * may reach it. Nothing here is fetched at runtime.
 */
internal object OfflineTranslatorLanguageCatalog {
    private val implicitTargetBaseline = OfflineTranslatorVersion(0, 8, 5)
    private val synchronousCatalogSince = OfflineTranslatorVersion(0, 8, 6)
    private val expandedCatalogSince = OfflineTranslatorVersion(0, 8, 6)

    val languages: List<OfflineTranslatorLanguage> =
        listOf(
            language("af", sourceSince = expandedCatalogSince),
            language("ar"),
            language("az"),
            language("be", targetSince = expandedCatalogSince),
            language("bg"),
            language("bn"),
            language("bs"),
            language("ca"),
            language("cs"),
            language("da"),
            language("de"),
            language("el"),
            language("en"),
            language("es"),
            language("et"),
            language("eu"),
            language("fa"),
            language("fi"),
            language("fr"),
            language("gl"),
            language("gu"),
            language("he"),
            language("hi"),
            language("hr"),
            language("hu"),
            language("id"),
            language("is"),
            language("it"),
            language("ja"),
            language("ka", sourceSince = OfflineTranslatorVersion(0, 8, 4)),
            language("kn"),
            language("ko"),
            language("lt"),
            language("lv"),
            language("ml"),
            language("mr", targetSince = expandedCatalogSince),
            language("ms"),
            language("nb"),
            language("nl"),
            language("nn", targetSince = null),
            language("no"),
            language("pl"),
            language("pt"),
            language("ro"),
            language("ru"),
            language("sk"),
            language("sl"),
            language("sq"),
            language("sr"),
            language("sv"),
            language("sw"),
            language("ta"),
            language("te"),
            language("th"),
            language("tl"),
            language("tr"),
            language("ug"),
            language("uk"),
            language("ur", targetSince = expandedCatalogSince),
            language("vi"),
            language("zh", displayTag = "zh-Hans"),
            language("zh_hant", displayTag = "zh-Hant"),
        )

    // The advertised v1 catalogs in v1.5.8 and v1.7.1 agree on these exclusions from White Noise's picker.
    private val unavailableInPerfect = setOf("af", "az", "be", "bs", "eu", "gl", "ka", "ms", "nn", "sq", "ug")

    private val byCode = languages.associateBy { it.code }

    /** Whether a shared catalog language is offered by the verified Perfect v1 releases. */
    fun offeredByPerfect(code: String): Boolean = code !in unavailableInPerfect

    /** Every code a reviewed release can translate from, in catalog order. */
    val sources: List<String> = languages.map { it.code }

    /** Every code a reviewed release can translate into, in catalog order. */
    val targets: List<String> = languages.filter { it.targetSince != null }.map { it.code }

    /** Whether some reviewed release can translate from [code]. */
    fun supportsSource(code: String): Boolean = code in byCode

    /** Whether some reviewed release can translate into [code], the rule for every saved or selected target. */
    fun supportsTarget(code: String): Boolean = byCode[code]?.targetSince != null

    /**
     * The catalog target for [locale]'s language, or null when the engine cannot translate into it. Traditional
     * Chinese, by script or by a Traditional-script region, maps to `zh_hant`; legacy ISO codes such as `iw` read
     * as their current form through the language tag, and Android's Filipino `fil` reads as the engine's `tl`.
     */
    fun targetFor(locale: Locale): String? {
        val language = locale.toLanguageTag().substringBefore('-').lowercase(Locale.ROOT)
        val traditional = locale.script == "Hant" || (locale.script.isEmpty() && locale.country in TRADITIONAL_REGIONS)
        val code =
            when {
                language == "zh" && traditional -> "zh_hant"
                language == "fil" -> "tl"
                else -> language
            }
        return code.takeIf(::supportsTarget)
    }

    /** Use the device language if offered. The legacy provider defaults only to targets available in 0.8.5. */
    fun systemTarget(provider: TranslationProvider = TranslationProvider.OFFLINE_TRANSLATOR): String =
        targetFor(Locale.getDefault())?.takeIf { target ->
            val introduced = checkNotNull(byCode.getValue(target).targetSince)
            val legacyTargetAvailable = introduced <= implicitTargetBaseline
            provider.showsLanguage(target) &&
                (provider != TranslationProvider.OFFLINE_TRANSLATOR || legacyTargetAvailable)
        } ?: FALLBACK_TARGET

    /** Whether a request may be submitted: detection (`""`) or a reviewed source, and a reviewed target. */
    fun supportsRequest(
        source: String,
        target: String,
    ): Boolean = (source.isEmpty() || supportsSource(source)) && supportsTarget(target)

    /** Legacy releases finish loading the catalog after binding. */
    fun needsCatalogProbe(engineVersion: String): Boolean =
        OfflineTranslatorVersion
            .parseSupported(engineVersion)
            ?.let { it < synchronousCatalogSince } ?: true

    /**
     * Why the installed [engineVersion] must not receive this pair, or null when it may. A direction added
     * after the installed version needs an update because the engine can otherwise substitute its default.
     */
    fun requestFailure(
        engineVersion: String,
        source: String,
        target: String,
    ): TranslationFailure? {
        if (!supportsRequest(source, target)) return TranslationFailure.INVALID_REQUEST
        val version = OfflineTranslatorVersion.parseSupported(engineVersion)
        val sourceSince = byCode[source]?.sourceSince ?: OfflineTranslatorVersion.minimum
        val targetSince = checkNotNull(byCode.getValue(target).targetSince)
        return when {
            version == null -> TranslationFailure.INCOMPATIBLE_ENGINE
            version < sourceSince || version < targetSince -> TranslationFailure.ENGINE_UPDATE_REQUIRED
            else -> null
        }
    }

    /**
     * The localized name of [code], or null outside the catalog. Labels come from the explicit display tag,
     * so Simplified and Traditional Chinese, and Norwegian, Bokmål and Nynorsk, stay distinguishable.
     */
    fun label(
        code: String,
        locale: Locale,
    ): String? =
        byCode[code]?.let { language ->
            Locale.forLanguageTag(language.displayTag).getDisplayName(locale).replaceFirstChar {
                it.titlecase(locale)
            }
        }

    /** [codes] in the reading order of their localized labels. */
    fun sortedByLabel(
        codes: List<String>,
        locale: Locale,
    ): List<String> {
        val collator = Collator.getInstance(locale)
        return codes.sortedWith(compareBy(collator) { label(it, locale).orEmpty() })
    }

    private const val FALLBACK_TARGET = "en"
    private val TRADITIONAL_REGIONS = setOf("TW", "HK", "MO")

    /** A language is bidirectional from its first release unless an explicit target threshold says otherwise. */
    private fun language(
        code: String,
        displayTag: String = code,
        sourceSince: OfflineTranslatorVersion = OfflineTranslatorVersion.minimum,
        targetSince: OfflineTranslatorVersion? = sourceSince,
    ): OfflineTranslatorLanguage = OfflineTranslatorLanguage(code, displayTag, sourceSince, targetSince)
}

/** Restrict choices to reviewed language codes for this provider. */
internal fun TranslationProvider.showsLanguage(code: String): Boolean =
    this != TranslationProvider.PERFECT_OFFLINE_TRANSLATOR || OfflineTranslatorLanguageCatalog.offeredByPerfect(code)
