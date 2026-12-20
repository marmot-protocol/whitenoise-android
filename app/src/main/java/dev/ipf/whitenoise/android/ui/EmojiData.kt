package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.content.res.Configuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale

data class EmojiEntry(
    val emoji: String,
    val name: String,
    val group: Int,
    val keywords: List<String>,
) {
    private val normalizedName = name.lowercase(Locale.ROOT)
    private val normalizedKeywords = keywords.map { it.lowercase(Locale.ROOT) }

    fun matchRank(normalizedQuery: String): Int? =
        when {
            normalizedName == normalizedQuery -> 0
            normalizedName.startsWith(normalizedQuery) -> 1
            else -> keywordOrSubstringRank(normalizedQuery)
        }

    private fun keywordOrSubstringRank(normalizedQuery: String): Int? {
        var keywordBest = Int.MAX_VALUE
        for (i in 0 until normalizedKeywords.size) {
            val kw = normalizedKeywords[i]
            val idx = kw.indexOf(normalizedQuery)
            if (idx == 0) {
                val rank = if (kw.length == normalizedQuery.length) 2 else 3
                if (rank < keywordBest) keywordBest = rank
                if (keywordBest == 2) break
            } else if (idx > 0 && keywordBest > 5) {
                keywordBest = 5
            }
        }
        return when {
            keywordBest <= 3 -> keywordBest
            normalizedName.contains(normalizedQuery) -> 4
            keywordBest == 5 -> 5
            else -> null
        }
    }
}

// Bundled Unicode set at assets/emoji.json plus the built-in artwork: categorized for browsing
// and keyworded (name + CLDR annotations) for search. Parsed once and cached.
object EmojiData {
    private const val SearchResultLimit = 96
    private const val SearchRankBuckets = 6
    private const val SymbolsGroup = 7

    @Volatile private var cache: List<EmojiEntry>? = null

    @Volatile private var localizedCache: Pair<String, List<EmojiEntry>>? = null

    /** Releases cached parsed Unicode keyword tables when backgrounded or under memory pressure. */
    internal fun trimMemory(trim: dev.ipf.whitenoise.android.media.PresentationMemoryTrim) {
        if (trim == dev.ipf.whitenoise.android.media.PresentationMemoryTrim.EMPTY) {
            localizedCache = null
            cache = null
        }
    }

    /** Returns cached localized emoji for [context]'s current locale list without disk IO, or null if cold. */
    internal fun cachedOrNull(context: Context): List<EmojiEntry>? {
        val localeKey = localeCacheKey(context.resources.configuration)
        return localizedCache?.takeIf { it.first == localeKey }?.second
    }

    /** Lazily warms [localizedCache] off Main so the first emoji picker open avoids cold JSON parsing. */
    internal suspend fun prewarm(context: Context) {
        if (cachedOrNull(context) != null) return
        val appContext = context.applicationContext
        withContext(Dispatchers.IO) { runCatching { load(appContext) } }
    }

    /** Refreshes built-in spoken search names from a configuration snapshot while reusing parsed Unicode data. */
    fun load(context: Context): List<EmojiEntry> {
        val configSnapshot = Configuration(context.resources.configuration)
        val localeKey = localeCacheKey(configSnapshot)
        val cached = localizedCache?.takeIf { it.first == localeKey }?.second
        return cached ?: loadLocalized(context, configSnapshot, localeKey)
    }

    private fun loadLocalized(
        context: Context,
        configSnapshot: Configuration,
        localeKey: String,
    ): List<EmojiEntry> {
        val base =
            load {
                context.applicationContext.assets
                    .open("emoji.json")
                    .bufferedReader()
                    .use { it.readText() }
            }
        if (base.isEmpty()) return emptyList()
        val localizedContext = context.createConfigurationContext(configSnapshot) ?: context
        return synchronized(this) {
            localizedCache?.takeIf { it.first == localeKey }?.second
                ?: base
                    .map { entry ->
                        val name = EmojiShortcodes.builtinName(entry.emoji)
                        if (name == null) {
                            entry
                        } else {
                            val spoken = localizedContext.getString(name)
                            entry.copy(name = spoken, keywords = entry.keywords + entry.name + spoken)
                        }
                    }.also { localizedCache = localeKey to it }
        }
    }

    private fun localeCacheKey(configuration: Configuration): String {
        val tags = configuration.locales.toLanguageTags()
        return tags.ifEmpty { Locale.getDefault().toLanguageTag() }
    }

    internal fun load(readEmojiJson: () -> String): List<EmojiEntry> {
        cache?.let { return it }
        return synchronized(this) {
            cache?.let { return it }
            val parsed = runCatching { parseEmojiJson(readEmojiJson()) }.getOrNull()
            if (parsed != null) {
                cache = parsed
                parsed
            } else {
                emptyList()
            }
        }
    }

    private fun parseEmojiJson(text: String): List<EmojiEntry> {
        val array = JSONArray(text)
        return buildList(array.length() + EmojiShortcodes.builtins.size) {
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val codes = obj.getJSONArray("k")
                val keywords =
                    buildList(codes.length()) {
                        for (j in 0 until codes.length()) {
                            add(codes.getString(j))
                        }
                    }
                add(EmojiEntry(obj.getString("e"), obj.getString("n"), obj.getInt("g"), keywords))
            }
            for (shortcode in EmojiShortcodes.builtins) {
                val name = shortcode.trim(':')
                val keywords =
                    if (name == "wn") {
                        listOf(shortcode, "white noise", "whitenoise")
                    } else {
                        listOf(shortcode, name.replace('_', ' '))
                    }
                add(EmojiEntry(shortcode, name, SymbolsGroup, keywords))
            }
        }
    }

    // Ranked name/keyword match: exact and prefix hits sort ahead of substring
    // hits, ties broken by source order. Empty query returns nothing (the picker
    // shows the categorized browse grid instead).
    fun search(
        all: List<EmojiEntry>,
        query: String,
        limit: Int = SearchResultLimit,
    ): List<EmojiEntry> {
        val normalizedQuery = query.trim().lowercase(Locale.ROOT)
        if (limit <= 0 || normalizedQuery.isEmpty()) return emptyList()
        val buckets = collectSearchBuckets(all, normalizedQuery, limit)
        return drainSearchBuckets(buckets, minOf(limit, all.size))
    }

    private fun collectSearchBuckets(
        all: List<EmojiEntry>,
        normalizedQuery: String,
        limit: Int,
    ): Array<ArrayList<EmojiEntry>?> {
        val buckets = arrayOfNulls<ArrayList<EmojiEntry>>(SearchRankBuckets)
        for (entry in all) {
            val rank = entry.matchRank(normalizedQuery)
            if (rank != null) {
                val bucket = buckets[rank] ?: ArrayList<EmojiEntry>().also { buckets[rank] = it }
                if (bucket.size < limit) {
                    bucket.add(entry)
                    if (rank == 0 && bucket.size >= limit) break
                }
            }
        }
        return buckets
    }

    private fun drainSearchBuckets(
        buckets: Array<ArrayList<EmojiEntry>?>,
        limit: Int,
    ): List<EmojiEntry> {
        val results = ArrayList<EmojiEntry>(limit)
        for (bucket in buckets) {
            if (bucket != null) {
                for (entry in bucket) {
                    results.add(entry)
                    if (results.size >= limit) return results
                }
            }
        }
        return results
    }
}
