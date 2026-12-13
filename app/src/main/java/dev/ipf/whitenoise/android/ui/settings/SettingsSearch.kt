package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import java.text.Normalizer
import java.util.Locale

/** Static UI metadata only. Never supply account values or other user content. */
internal data class SettingsSearchEntry(
    val id: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val categoryRes: Int,
    val destination: SettingsDetail?,
    val itemKey: String? = null,
    val rowKey: String? = null,
    @param:StringRes val summaryRes: Int? = null,
    @param:StringRes val aliasesRes: Int? = null,
    val accountRequired: Boolean = false,
    val developerRequired: Boolean = false,
    val nonAmoledRequired: Boolean = false,
    val pushRequired: Boolean = false,
    val additionalAliasLabelRes: List<Int> = emptyList(),
)

internal data class SettingsSearchEligibility(
    val hasAccount: Boolean,
    val developer: Boolean,
    val amoled: Boolean,
    val pushAvailable: Boolean,
    val hiddenIds: Set<String> = emptySet(),
) {
    @Suppress("ComplexCondition") // Independent declarative visibility prerequisites must all hold.
    fun allows(entry: SettingsSearchEntry): Boolean =
        entry.id !in hiddenIds &&
            (!entry.accountRequired || hasAccount) &&
            (!entry.developerRequired || developer) &&
            (!entry.nonAmoledRequired || !amoled) &&
            (!entry.pushRequired || pushAvailable)
}

private val COMBINING_MARKS = Regex("\\p{M}+")
private val WHITESPACE = Regex("\\s+")
private const val ASCII_UPPER_BOUND = 0x80
private const val ASCII_CASE_OFFSET = 32

internal fun normalizeSettingsQuery(value: String): String =
    when {
        value.isEmpty() -> ""
        isAsciiString(value) -> normalizeAsciiSettingsQuery(value)
        else ->
            Normalizer
                .normalize(value, Normalizer.Form.NFD)
                .replace(COMBINING_MARKS, "")
                .lowercase(Locale.ROOT)
                .trim()
                .replace(WHITESPACE, " ")
    }

private fun isAsciiString(value: String): Boolean {
    for (i in 0 until value.length) {
        if (value[i].code >= ASCII_UPPER_BOUND) return false
    }
    return true
}

private fun isAsciiRegexWhitespace(ch: Char): Boolean =
    when (ch) {
        ' ', '\t', '\n', '\r', '\u000B', '\u000C' -> true
        else -> false
    }

private fun normalizeAsciiSettingsQuery(value: String): String {
    val len = value.length
    var start = 0
    while (start < len && value[start].isWhitespace()) start++
    var end = len
    while (end > start && value[end - 1].isWhitespace()) end--
    if (start == end) return ""
    val sb = StringBuilder(end - start)
    var inWhitespace = false
    for (i in start until end) {
        val ch = value[i]
        if (isAsciiRegexWhitespace(ch)) {
            if (!inWhitespace) {
                sb.append(' ')
                inWhitespace = true
            }
        } else {
            inWhitespace = false
            sb.append(if (ch in 'A'..'Z') (ch.code + ASCII_CASE_OFFSET).toChar() else ch)
        }
    }
    return sb.toString()
}

internal const val SETTINGS_SEARCH_MAX_QUERY = 160

/** Resolved once per locale/eligibility revision; each edit touches only these bounded strings. */
internal class SettingsSearchDocument(
    val entry: SettingsSearchEntry,
    val title: String,
    val category: String,
    val summary: String,
    aliases: String,
) {
    internal val normalizedTitle = normalizeSettingsQuery(title)
    internal val normalizedTitleWords = if (normalizedTitle.isEmpty()) emptyList() else normalizedTitle.split(' ')
    internal val normalizedAliases = aliases.split('|').map(::normalizeSettingsQuery).filter(String::isNotEmpty)
    internal val fields =
        listOf(normalizedTitle, normalizeSettingsQuery(summary), normalizeSettingsQuery(category)) + normalizedAliases
}

internal fun prepareSettingsSearch(
    entries: List<SettingsSearchEntry>,
    eligibility: SettingsSearchEligibility,
    resolve: (Int) -> String,
): List<SettingsSearchDocument> =
    entries.filter(eligibility::allows).map { entry ->
        SettingsSearchDocument(
            entry,
            resolve(entry.titleRes),
            resolve(entry.categoryRes),
            entry.summaryRes?.let(resolve).orEmpty(),
            (listOfNotNull(entry.aliasesRes) + entry.additionalAliasLabelRes)
                .joinToString("|") { resolve(it) },
        )
    }

private data class SettingsSearchMatch(
    val document: SettingsSearchDocument,
    val tier: Int,
    val titleCoverage: Int,
    val fieldStrength: Int,
    val catalogIndex: Int,
)

/**
 * Every token is required, including infixes; deterministic title strength precedes metadata.
 * Numeric ranking tiers are kept explicitly in rank order.
 */
@Suppress("CyclomaticComplexMethod", "MagicNumber")
internal fun searchSettings(
    documents: List<SettingsSearchDocument>,
    query: String,
): List<SettingsSearchDocument> {
    val phrase = normalizeSettingsQuery(query.take(SETTINGS_SEARCH_MAX_QUERY))
    if (phrase.isEmpty()) return emptyList()
    val tokens = phrase.split(' ').distinct()
    return documents
        .mapIndexedNotNull { index, document ->
            if (!tokens.all { token -> document.fields.any { token in it } }) return@mapIndexedNotNull null
            val title = document.normalizedTitle
            val tier =
                when {
                    title == phrase || phrase in document.normalizedAliases -> 0
                    title.startsWith(phrase) -> 1
                    document.normalizedTitleWords.any { it.startsWith(phrase) } -> 2
                    tokens.all { token -> document.normalizedTitleWords.any { it.startsWith(token) } } -> 3
                    phrase in title -> 4
                    tokens.all { it in title } -> 5
                    else -> 6
                }
            val titleCoverage = tokens.count { it in title }
            val fieldStrength = tokens.sumOf { token -> document.fields.indexOfFirst { token in it }.coerceAtLeast(0) }
            SettingsSearchMatch(document, tier, titleCoverage, fieldStrength, index)
        }.sortedWith(
            compareBy<SettingsSearchMatch>(
                { it.tier },
                { -it.titleCoverage },
                { it.fieldStrength },
                { it.catalogIndex },
            ),
        ).map { it.document }
}

@Composable
internal fun rememberDeferredSettingsCatalog(active: Boolean): List<SettingsSearchEntry> {
    val firstRun = LocalFirstRunSettings.current
    return remember(active, firstRun) {
        if (!active) return@remember emptyList()
        val entries = settingsSearchCatalog()
        if (firstRun == null) entries else entries.filter(firstRun::searchable)
    }
}

internal fun prepareSettingsSearchIfOpen(
    searchOpen: Boolean,
    entries: List<SettingsSearchEntry>,
    eligibility: SettingsSearchEligibility,
    resolveString: (Int) -> String,
): List<SettingsSearchDocument> =
    if (searchOpen) {
        prepareSettingsSearch(entries, eligibility, resolveString)
    } else {
        emptyList()
    }

@Composable
internal fun rememberSettingsSearchResults(
    searchOpen: Boolean,
    documents: List<SettingsSearchDocument>,
    query: String,
): List<SettingsSearchDocument> =
    remember(searchOpen, documents, query) {
        if (searchOpen) searchSettings(documents, query) else emptyList()
    }
