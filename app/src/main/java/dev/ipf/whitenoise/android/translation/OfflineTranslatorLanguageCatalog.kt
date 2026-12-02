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
    val sourceSince: String,
    val targetSince: String?,
)

/** Picker codes from the reviewed engine catalog, sorted by [label] for the current display locale. */
internal class TranslationLanguageChoices(
    val codes: List<String>,
    val label: (String) -> String,
)

/**
 * The reviewed capability catalog of the Offline Translator releases White Noise accepts. It mirrors each
 * release's bundled index, pinned with its provenance in the test fixture
 * `translation/offline-translator-catalogs.json`, and every picker, saved choice and request check reads it.
 * The engine matches codes exactly and substitutes its own default for an unknown target, so no other code
 * may reach it. Nothing here is fetched at runtime.
 */
internal object OfflineTranslatorLanguageCatalog {
    private const val LAST_LEGACY_RELEASE = "0.8.5"
    private const val FIRST_SYNCHRONOUS_CATALOG_RELEASE = "0.8.6"

    /** Engine releases whose bundled catalog and Binder contract were reviewed, oldest first. */
    val engineVersions: List<String> = listOf("0.8.3", "0.8.4", LAST_LEGACY_RELEASE, FIRST_SYNCHRONOUS_CATALOG_RELEASE, "0.8.7")

    val languages: List<OfflineTranslatorLanguage> =
        listOf(
            language("af", sourceSince = FIRST_SYNCHRONOUS_CATALOG_RELEASE),
            language("ar"),
            language("az"),
            language("be", targetSince = FIRST_SYNCHRONOUS_CATALOG_RELEASE),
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
            language("ka", sourceSince = "0.8.4"),
            language("kn"),
            language("ko"),
            language("lt"),
            language("lv"),
            language("ml"),
            language("mr", targetSince = FIRST_SYNCHRONOUS_CATALOG_RELEASE),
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
            language("ur", targetSince = FIRST_SYNCHRONOUS_CATALOG_RELEASE),
            language("vi"),
            language("zh", displayTag = "zh-Hans"),
            language("zh_hant", displayTag = "zh-Hant"),
        )

    private val byCode = languages.associateBy { it.code }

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

    /** Keep the existing implicit targets usable without upgrading the companion app. */
    fun systemTarget(): String =
        targetFor(Locale.getDefault())?.takeIf { target ->
            requestFailure(LAST_LEGACY_RELEASE, "", target) == null
        } ?: FALLBACK_TARGET

    /** Whether a request may be submitted: detection (`""`) or a reviewed source, and a reviewed target. */
    fun supportsRequest(
        source: String,
        target: String,
    ): Boolean = (source.isEmpty() || supportsSource(source)) && supportsTarget(target)

    /** Legacy releases finish loading the catalog after binding. */
    fun needsCatalogProbe(engineVersion: String): Boolean = !hasRelease(engineVersion, FIRST_SYNCHRONOUS_CATALOG_RELEASE)

    /**
     * Why the installed [engineVersion] must not receive this pair, or null when it may. A code that only a
     * newer reviewed release lists needs an engine update, since the older engine would silently swap it for
     * its default. Anything outside the catalog is invalid and is never passed through.
     */
    fun requestFailure(
        engineVersion: String,
        source: String,
        target: String,
    ): TranslationFailure? =
        when {
            !supportsRequest(source, target) -> TranslationFailure.INVALID_REQUEST
            engineVersion !in engineVersions -> TranslationFailure.INCOMPATIBLE_ENGINE
            (source.isNotEmpty() && !hasRelease(engineVersion, byCode.getValue(source).sourceSince)) ||
                !hasRelease(engineVersion, checkNotNull(byCode.getValue(target).targetSince)) ->
                TranslationFailure.ENGINE_UPDATE_REQUIRED
            else -> null
        }

    private fun hasRelease(
        engineVersion: String,
        since: String,
    ): Boolean = engineVersions.indexOf(engineVersion) >= engineVersions.indexOf(since)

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

    private fun language(
        code: String,
        displayTag: String = code,
        sourceSince: String = engineVersions.first(),
        targetSince: String? = sourceSince,
    ): OfflineTranslatorLanguage = OfflineTranslatorLanguage(code, displayTag, sourceSince, targetSince)
}
