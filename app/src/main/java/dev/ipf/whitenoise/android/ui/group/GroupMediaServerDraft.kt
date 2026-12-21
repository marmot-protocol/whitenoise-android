package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppBlobEndpointFfi
import java.net.IDN
import java.net.URI
import java.util.Locale

internal const val BLOSSOM_LOCATOR_KIND_V1 = "blossom-v1"
internal const val MAX_GROUP_MEDIA_SERVERS = 16
internal const val MAX_GROUP_MEDIA_SERVER_URL_BYTES = 2048

private const val HTTPS_SCHEME = "https"
private const val HTTPS_DEFAULT_PORT = 443
private const val MIN_PORT = 1
private const val MAX_PORT = 65535
private const val ASCII_MAX = 0x7F
private const val HEX_MASK = 0xF
private const val HEX_SHIFT = 4
private const val PERCENT_ESCAPE_LEN = 3
private const val HEX_DIGITS = "0123456789ABCDEF"
private const val LTR_ISOLATE_START = '\u2066'
private const val LTR_ISOLATE_END = '\u2069'

/** One endpoint row in the media-server editor draft, preserving its native [locatorKind]. */
internal data class GroupMediaServerEntry(
    val locatorKind: String,
    val baseUrl: String,
) {
    /** Only `blossom-v1` servers are editable; unknown locator kinds stay displayed and untouched. */
    val isEditable: Boolean
        get() = locatorKind == BLOSSOM_LOCATOR_KIND_V1

    /** Exact normalized URL (preserving path trailing slashes) used for diff and committed matching. */
    val exactNormalizedUrl: String
        get() = normalizeMediaServerUrlOrRaw(baseUrl)

    /** Trailing-slash-stripped key used solely for duplicate-add detection and default-list equality. */
    val dedupeKey: String
        get() = exactNormalizedUrl.trimEnd('/')
}

/** Immediate client-side validation outcomes; MDK remains authoritative on commit. */
internal enum class MediaServerAddError {
    NonHttps,
    Invalid,
    Duplicate,
    Full,
}

/** Result of attempting to append a user-entered server address to a [GroupMediaServerDraft]. */
internal sealed interface MediaServerAddResult {
    data class Added(
        val draft: GroupMediaServerDraft,
        val entry: GroupMediaServerEntry,
    ) : MediaServerAddResult

    data class Rejected(
        val reason: MediaServerAddError,
    ) : MediaServerAddResult
}

/** Difference between the active draft and the latest committed endpoint list. */
internal data class GroupMediaServerDiff(
    val added: List<String>,
    val removed: List<String>,
    val orderChanged: Boolean,
) {
    val hasChanges: Boolean
        get() = added.isNotEmpty() || removed.isNotEmpty() || orderChanged
}

/** Pure editing state for a group's encrypted-media blob endpoints. */
internal data class GroupMediaServerDraft(
    val entries: List<GroupMediaServerEntry>,
) {
    val isFull: Boolean
        get() = entries.size >= MAX_GROUP_MEDIA_SERVERS

    /** True when the entry at [index] is an editable Blossom server and removing it leaves at least one server. */
    fun canRemove(index: Int): Boolean {
        val entry = entries.getOrNull(index) ?: return false
        return entry.isEditable && entries.size > 1
    }

    /** Validates, normalizes, and appends [rawInput] as a `blossom-v1` entry in insertion order. */
    fun add(rawInput: String): MediaServerAddResult {
        if (isFull) return MediaServerAddResult.Rejected(MediaServerAddError.Full)
        val parsed =
            when (val result = parseAndNormalizeMediaServerUrl(rawInput)) {
                is ParsedMediaServerUrl.Valid -> result
                is ParsedMediaServerUrl.Failure -> return MediaServerAddResult.Rejected(result.error)
            }
        if (entries.any { it.isEditable && it.dedupeKey == parsed.dedupeKey }) {
            return MediaServerAddResult.Rejected(MediaServerAddError.Duplicate)
        }
        val added = GroupMediaServerEntry(BLOSSOM_LOCATOR_KIND_V1, parsed.normalizedUrl)
        return MediaServerAddResult.Added(copy(entries = entries + added), added)
    }

    /** Removes the editable server at [index] if permitted; otherwise returns this draft unchanged. */
    fun removeAt(index: Int): GroupMediaServerDraft =
        if (canRemove(index)) {
            copy(entries = entries.filterIndexed { currentIndex, _ -> currentIndex != index })
        } else {
            this
        }

    /**
     * True when [defaultServers] is empty, no slots remain under the 16-server cap, or the ordered list of
     * editable `blossom-v1` keys already matches the capped deployment defaults in exact order.
     */
    fun matchesDefaultBlossomServers(defaultServers: List<String>): Boolean {
        val normalizedDefaults = parseDefaultServers(defaultServers)
        if (normalizedDefaults.isEmpty()) return true
        val availableSlots = (MAX_GROUP_MEDIA_SERVERS - entries.count { !it.isEditable }).coerceAtLeast(0)
        if (availableSlots == 0) return true
        val currentKeys = entries.filter(GroupMediaServerEntry::isEditable).map(GroupMediaServerEntry::dedupeKey)
        return currentKeys == normalizedDefaults.take(availableSlots).map(GroupMediaServerEntry::dedupeKey)
    }

    /**
     * Replaces editable `blossom-v1` entries with [defaultServers] in deployment order at the first editable
     * slot while preserving non-`blossom-v1` entries at their original relative positions. Reuses a matching
     * committed `blossom-v1` entry's exact URL spelling when its dedupe key matches so trailing-slash
     * differences do not create spurious diffs.
     */
    fun withDefaultBlossomServers(
        defaultServers: List<String>,
        committed: List<AppBlobEndpointFfi> = emptyList(),
    ): GroupMediaServerDraft {
        val defaults = parseDefaultServers(defaultServers)
        if (defaults.isEmpty()) return this
        val preserved = entries.filterNot(GroupMediaServerEntry::isEditable)
        val committedByKey =
            committed
                .asSequence()
                .filter { it.locatorKind == BLOSSOM_LOCATOR_KIND_V1 }
                .map { GroupMediaServerEntry(it.locatorKind, it.baseUrl.trim()) }
                .associateBy(GroupMediaServerEntry::dedupeKey)
        val availableSlots = (MAX_GROUP_MEDIA_SERVERS - preserved.size).coerceAtLeast(0)
        val resolvedDefaults =
            defaults.take(availableSlots).map { defaultEntry ->
                committedByKey[defaultEntry.dedupeKey] ?: defaultEntry
            }
        val firstEditable = entries.indexOfFirst(GroupMediaServerEntry::isEditable)
        val updated =
            if (firstEditable == -1) {
                preserved + resolvedDefaults
            } else {
                val before = entries.take(firstEditable).filterNot(GroupMediaServerEntry::isEditable)
                val after = entries.drop(firstEditable).filterNot(GroupMediaServerEntry::isEditable)
                before + resolvedDefaults + after
            }
        return copy(entries = updated)
    }

    /** Computes exact added/removed URLs and surviving-entry order changes against the latest [committed] endpoints. */
    fun diffAgainst(committed: List<AppBlobEndpointFfi>): GroupMediaServerDiff {
        val nonBlankCommitted = committed.filter { it.baseUrl.isNotBlank() }
        val committedNormalized =
            nonBlankCommitted.map { endpoint ->
                endpoint.locatorKind to normalizeMediaServerUrlOrRaw(endpoint.baseUrl)
            }
        val draftNormalized = entries.map { entry -> entry.locatorKind to entry.exactNormalizedUrl }
        val committedSet = committedNormalized.toSet()
        val draftSet = draftNormalized.toSet()
        val added =
            entries
                .filter { entry -> (entry.locatorKind to entry.exactNormalizedUrl) !in committedSet }
                .map(GroupMediaServerEntry::baseUrl)
        val removed =
            nonBlankCommitted
                .filter { endpoint ->
                    (endpoint.locatorKind to normalizeMediaServerUrlOrRaw(endpoint.baseUrl)) !in draftSet
                }.map { it.baseUrl.trim() }
        val survivingCommitted = committedNormalized.filter { it in draftSet }
        val survivingDraft = draftNormalized.filter { it in committedSet }
        val orderChanged = survivingDraft != survivingCommitted
        return GroupMediaServerDiff(added = added, removed = removed, orderChanged = orderChanged)
    }

    /** Save is enabled only when the draft has 1..16 servers and differs from [committed] in value or order. */
    fun canSave(committed: List<AppBlobEndpointFfi>): Boolean =
        entries.size in 1..MAX_GROUP_MEDIA_SERVERS &&
            diffAgainst(committed).hasChanges

    /** Converts the draft into FFI endpoints while preserving every entry's own `locatorKind` end-to-end. */
    fun toEndpoints(): List<AppBlobEndpointFfi> = entries.map { AppBlobEndpointFfi(it.locatorKind, it.baseUrl) }

    companion object {
        /** Seeds an editor draft directly from the group's authoritative endpoints. */
        fun fromEndpoints(endpoints: List<AppBlobEndpointFfi>): GroupMediaServerDraft =
            GroupMediaServerDraft(
                endpoints
                    .map { endpoint ->
                        GroupMediaServerEntry(
                            locatorKind = endpoint.locatorKind,
                            baseUrl = endpoint.baseUrl.trim(),
                        )
                    }.filter { it.baseUrl.isNotEmpty() },
            )

        /** Normalizes and deduplicates deployment default URLs into `blossom-v1` entries in order. */
        private fun parseDefaultServers(defaultServers: List<String>): List<GroupMediaServerEntry> {
            val seenKeys = HashSet<String>()
            return defaultServers.mapNotNull { raw ->
                val valid =
                    parseAndNormalizeMediaServerUrl(raw) as? ParsedMediaServerUrl.Valid
                        ?: return@mapNotNull null
                if (!seenKeys.add(valid.dedupeKey)) return@mapNotNull null
                GroupMediaServerEntry(BLOSSOM_LOCATOR_KIND_V1, valid.normalizedUrl)
            }
        }
    }
}

/** Strips control and BiDi formatting characters and wraps [url] in Unicode LTR isolates for safe RTL display. */
internal fun formatLtrUrl(url: String): String {
    val sanitized = url.filterNot(::isUnsafeUrlControl)
    return "$LTR_ISOLATE_START$sanitized$LTR_ISOLATE_END"
}

/** True for ISO control characters and Unicode BiDi formatting controls that can spoof or break URL display. */
private fun isUnsafeUrlControl(ch: Char): Boolean =
    when {
        Character.isISOControl(ch) -> true
        ch == '\u061C' -> true
        ch in '\u200E'..'\u200F' -> true
        ch in '\u202A'..'\u202E' -> true
        ch in '\u2066'..'\u2069' -> true
        else -> false
    }

private sealed interface ParsedMediaServerUrl {
    data class Valid(
        val normalizedUrl: String,
        val dedupeKey: String,
    ) : ParsedMediaServerUrl

    data class Failure(
        val error: MediaServerAddError,
    ) : ParsedMediaServerUrl
}

/**
 * Validates and normalizes a user-entered server URL:
 * - prefixes `https://` when no scheme separator (`://`) is given,
 * - compares scheme case-insensitively and requires `https`,
 * - rejects userinfo, query, fragment, dangling `:`, and out-of-range ports,
 * - converts IDN hostnames via `IDN.toASCII` and UTF-8 percent-encodes non-ASCII path segments,
 * - enforces the 2048-byte UTF-8 limit on both input and normalized form.
 */
@Suppress("ReturnCount")
private fun parseAndNormalizeMediaServerUrl(rawInput: String): ParsedMediaServerUrl {
    val trimmed = rawInput.trim()
    val candidate = if ("://" in trimmed) trimmed else "$HTTPS_SCHEME://$trimmed"
    val invalidPrefix =
        trimmed.isEmpty() ||
            trimmed.any(::isUnsafeUrlControl) ||
            candidate.toByteArray(Charsets.UTF_8).size > MAX_GROUP_MEDIA_SERVER_URL_BYTES
    if (invalidPrefix) {
        return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    }
    val uri =
        runCatching { URI(candidate) }.getOrNull()
            ?: return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (!uri.isAbsolute || scheme.isNullOrEmpty()) {
        return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    }
    if (scheme != HTTPS_SCHEME) {
        return ParsedMediaServerUrl.Failure(MediaServerAddError.NonHttps)
    }
    if (listOf(uri.rawUserInfo, uri.rawQuery, uri.rawFragment).any { it != null }) {
        return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    }
    val authority =
        parseAuthority(uri.rawAuthority)
            ?: return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    val portPart = if (authority.port == -1 || authority.port == HTTPS_DEFAULT_PORT) "" else ":${authority.port}"
    val encodedPath = normalizeEncodedPath(uri.rawPath.orEmpty())
    val normalized = "$HTTPS_SCHEME://${authority.asciiHost}$portPart$encodedPath"
    if (normalized.toByteArray(Charsets.UTF_8).size > MAX_GROUP_MEDIA_SERVER_URL_BYTES) {
        return ParsedMediaServerUrl.Failure(MediaServerAddError.Invalid)
    }
    return ParsedMediaServerUrl.Valid(
        normalizedUrl = normalized,
        dedupeKey = normalized.trimEnd('/'),
    )
}

private data class ParsedAuthority(
    val asciiHost: String,
    val port: Int,
)

/** Validates authority host and optional port, rejecting userinfo, missing hosts, and invalid ports. */
@Suppress("ReturnCount")
private fun parseAuthority(rawAuthority: String?): ParsedAuthority? {
    if (rawAuthority.isNullOrBlank() || '@' in rawAuthority) return null
    val (rawHost, rawPort) = splitHostAndPort(rawAuthority) ?: return null
    val port = parsePort(rawPort) ?: return null
    val asciiHost = normalizeHost(rawHost, port) ?: return null
    return ParsedAuthority(asciiHost = asciiHost, port = port)
}

/** Splits an authority string into its raw host (IPv6 literal or domain) and optional port digits. */
@Suppress("ReturnCount")
private fun splitHostAndPort(rawAuthority: String): Pair<String, String?>? {
    if (rawAuthority.startsWith("[")) {
        val close = rawAuthority.indexOf(']')
        if (close <= 1) return null
        val host = rawAuthority.substring(0, close + 1)
        val remainder = rawAuthority.substring(close + 1)
        return when {
            remainder.isEmpty() -> host to null
            remainder.startsWith(":") -> {
                val portPart = remainder.substring(1)
                if (portPart.isEmpty()) null else host to portPart
            }
            else -> null
        }
    }
    val firstColon = rawAuthority.indexOf(':')
    if (firstColon == -1) return rawAuthority to null
    if (rawAuthority.indexOf(':', firstColon + 1) != -1) return null
    val host = rawAuthority.substring(0, firstColon)
    val portPart = rawAuthority.substring(firstColon + 1)
    return if (host.isEmpty() || portPart.isEmpty()) null else host to portPart
}

/** Parses an optional TCP port in 1..65535, returning -1 when omitted or null when invalid. */
@Suppress("ReturnCount")
private fun parsePort(rawPort: String?): Int? {
    if (rawPort == null) return -1
    if (rawPort.isEmpty() || !rawPort.all { it in '0'..'9' }) return null
    val port = rawPort.toIntOrNull() ?: return null
    return port.takeIf { it in MIN_PORT..MAX_PORT }
}

/** Lowercases IPv6 literals or converts domain labels (including IDN) to lowercase ASCII via IDN.toASCII. */
@Suppress("ReturnCount")
private fun normalizeHost(
    rawHost: String,
    port: Int,
): String? {
    if (rawHost.isBlank()) return null
    if (rawHost.startsWith("[")) {
        if ('%' in rawHost) return null
        val lower = rawHost.lowercase(Locale.ROOT)
        val parsed = runCatching { URI(HTTPS_SCHEME, null, lower, port, null, null, null) }.getOrNull()
        return lower.takeIf { parsed?.host != null }
    }
    if (rawHost.any { it.isWhitespace() || it == '%' || it.code < ' '.code }) return null
    val ascii =
        runCatching { IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES) }
            .getOrNull()
            ?.lowercase(Locale.ROOT)
            ?: return null
    if (ascii.isEmpty() || ".." in ascii) return null
    if (ascii.startsWith('.') || ascii.endsWith('.')) return null
    val validated = runCatching { URI(HTTPS_SCHEME, null, ascii, port, null, null, null) }.getOrNull()
    return ascii.takeIf { validated?.host != null }
}

/** Canonicalizes valid `%xx` escapes to uppercase and UTF-8 percent-encodes non-ASCII path code points. */
private fun normalizeEncodedPath(rawPath: String): String {
    if ('%' !in rawPath && rawPath.all { it.code in 0..ASCII_MAX }) return rawPath
    val out = StringBuilder(rawPath.length)
    var index = 0
    while (index < rawPath.length) {
        val escaped = upperHexEscapeAt(rawPath, index)
        if (escaped != null) {
            out.append(escaped)
            index += PERCENT_ESCAPE_LEN
            continue
        }
        val codePoint = rawPath.codePointAt(index)
        val charCount = Character.charCount(codePoint)
        if (codePoint <= ASCII_MAX) {
            out.append(rawPath[index])
        } else {
            val bytes = rawPath.substring(index, index + charCount).toByteArray(Charsets.UTF_8)
            for (byte in bytes) {
                val unsigned = byte.toInt()
                out.append('%')
                out.append(HEX_DIGITS[(unsigned ushr HEX_SHIFT) and HEX_MASK])
                out.append(HEX_DIGITS[unsigned and HEX_MASK])
            }
        }
        index += charCount
    }
    return out.toString()
}

/** Returns the uppercase `%XX` escape at [index], or null if [index] does not start a valid hex escape. */
private fun upperHexEscapeAt(
    path: String,
    index: Int,
): String? {
    if (path[index] != '%' || index + 2 >= path.length) return null
    val hi = path[index + 1].uppercaseChar()
    val lo = path[index + 2].uppercaseChar()
    return if (hi in HEX_DIGITS && lo in HEX_DIGITS) "%$hi$lo" else null
}

/** Exact normalized URL when parsable as a valid https endpoint; otherwise the trimmed raw string. */
private fun normalizeMediaServerUrlOrRaw(url: String): String {
    val trimmed = url.trim()
    val valid = parseAndNormalizeMediaServerUrl(trimmed) as? ParsedMediaServerUrl.Valid
    return valid?.normalizedUrl ?: trimmed
}
