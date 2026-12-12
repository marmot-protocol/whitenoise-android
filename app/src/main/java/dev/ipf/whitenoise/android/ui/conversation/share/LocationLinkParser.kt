package dev.ipf.whitenoise.android.ui.conversation.share

import java.util.Locale
import kotlin.math.abs

private const val HTTPS_SCHEME_PREFIX = "https://"
private const val MAX_LOCATION_URL_LENGTH = 2048
private const val MAX_DECIMAL_LENGTH = 32
private const val MAX_LATITUDE = 90.0
private const val MAX_LONGITUDE = 180.0
private const val MAX_ZOOM = 30.0
private const val PERCENT_COMMA = "%2c"
private const val PERCENT_COMMA_LENGTH = 3
private const val GOOGLE_AT_MARKER = "/@"
private const val GOOGLE_DATA_MARKER = "/data="
private const val GOOGLE_PIN_LAT_PREFIX = "3d"
private const val GOOGLE_PIN_LON_PREFIX = "4d"
private const val KAGI_PINS_PREFIX = "maps/pins/"
private const val AUTHORITY_FORBIDDEN_CHARS = "@:\\"
private const val MAX_ASCII_CODE = 127
private val GOOGLE_LOCATION_PATH_PREFIXES = listOf("maps/@", "maps/place/", "maps/search/")
private val OSM_STATIC_PATHS = setOf("", "search", "search/")
private val OSM_OBJECT_PREFIXES = listOf("node/", "way/", "relation/")
private val PLAIN_DECIMAL_PATTERN = Regex("""-?[0-9]+(?:\.[0-9]+)?""")

/**
 * Parses explicit-coordinate HTTPS URLs from supported maps hosts (Google Maps, Apple Maps, OpenStreetMap, and
 * Kagi Maps) strictly locally with no network access. Unsupported hosts, redirect short links, non-HTTPS URLs, and
 * malformed or out-of-range coordinates return null.
 */
internal fun parseLocationUrl(url: String): SharedLocation? {
    if (url.length > MAX_LOCATION_URL_LENGTH || !url.startsWith(HTTPS_SCHEME_PREFIX, ignoreCase = true)) {
        return null
    }
    val afterScheme = url.substring(HTTPS_SCHEME_PREFIX.length)
    val beforeFragment = afterScheme.substringBefore('#')
    val fragment = afterScheme.substringAfter('#', missingDelimiterValue = "")
    val beforeQuery = beforeFragment.substringBefore('?')
    val query = beforeFragment.substringAfter('?', missingDelimiterValue = "")
    val rawAuthority = beforeQuery.substringBefore('/')
    val page = beforeQuery.substringAfter('/', missingDelimiterValue = "")
    val invalidAuthority =
        rawAuthority.isEmpty() ||
            rawAuthority.any { it.code > MAX_ASCII_CODE || it in AUTHORITY_FORBIDDEN_CHARS || it.isWhitespace() }
    return if (invalidAuthority) {
        null
    } else {
        when (val host = rawAuthority.lowercase(Locale.ROOT)) {
            "maps.google.com", "www.google.com", "google.com" -> parseGoogleLocation(host, page, query, fragment)
            "maps.apple.com" -> parseAppleLocation(page, query)
            "www.openstreetmap.org", "openstreetmap.org" -> parseOpenStreetMapLocation(page, query, fragment)
            "kagi.com" -> parseKagiLocation(page, query, fragment)
            else -> null
        }
    }
}

private fun parseGoogleLocation(
    host: String,
    page: String,
    query: String,
    fragment: String,
): SharedLocation? {
    val normalizedPage = page.lowercase(Locale.ROOT)
    return when {
        normalizedPage.isEmpty() ->
            if (host == "maps.google.com" && fragment.isEmpty()) {
                queryParam(query, "q")?.let(::parseCoordinatePair)
            } else {
                null
            }
        normalizedPage == "maps" || normalizedPage == "maps/" ->
            if (fragment.isEmpty()) queryParam(query, "q")?.let(::parseCoordinatePair) else null
        normalizedPage == "maps/search" || normalizedPage == "maps/search/" ->
            queryParam(query, "query")?.let(::parseCoordinatePair)
        GOOGLE_LOCATION_PATH_PREFIXES.any { normalizedPage.startsWith(it) } -> parseGooglePathLocation(page)
        else -> null
    }
}

private fun parseGooglePathLocation(page: String): SharedLocation? {
    val dataIndex = page.indexOf(GOOGLE_DATA_MARKER, ignoreCase = true)
    val beforeData = if (dataIndex >= 0) page.substring(0, dataIndex) else page
    val atIndex = beforeData.lastIndexOf(GOOGLE_AT_MARKER)
    val viewportLocation =
        if (atIndex >= 0) {
            val view = beforeData.substring(atIndex + GOOGLE_AT_MARKER.length).substringBefore('/')
            val viewParts = view.split(',')
            val viewLat = viewParts.getOrNull(0)?.let { parsePlainDecimal(it, MAX_LATITUDE) }
            val viewLon = viewParts.getOrNull(1)?.let { parsePlainDecimal(it, MAX_LONGITUDE) }
            if (viewLat != null && viewLon != null) {
                SharedLocation(latitude = viewLat, longitude = viewLon, accuracyMeters = null)
            } else {
                null
            }
        } else {
            null
        }
    var lastPinPair: Pair<String, String>? = null
    if (dataIndex >= 0) {
        val dataTokens = page.substring(dataIndex + GOOGLE_DATA_MARKER.length).substringBefore('/').split('!')
        for (index in 0 until dataTokens.lastIndex) {
            val current = dataTokens[index]
            val next = dataTokens[index + 1]
            if (current.startsWith(GOOGLE_PIN_LAT_PREFIX, ignoreCase = true) &&
                next.startsWith(GOOGLE_PIN_LON_PREFIX, ignoreCase = true)
            ) {
                val latVal = current.substring(GOOGLE_PIN_LAT_PREFIX.length)
                val lonVal = next.substring(GOOGLE_PIN_LON_PREFIX.length)
                lastPinPair = latVal to lonVal
            }
        }
    }
    return if (lastPinPair != null) {
        val pinLat = parsePlainDecimal(lastPinPair.first, MAX_LATITUDE)
        val pinLon = parsePlainDecimal(lastPinPair.second, MAX_LONGITUDE)
        if (pinLat != null && pinLon != null) {
            SharedLocation(latitude = pinLat, longitude = pinLon, accuracyMeters = null)
        } else {
            null
        }
    } else {
        viewportLocation
    }
}

private fun parseAppleLocation(
    page: String,
    query: String,
): SharedLocation? =
    when (page.lowercase(Locale.ROOT)) {
        "place", "place/" -> queryParam(query, "coordinate")?.let(::parseCoordinatePair)
        "" -> queryParam(query, "ll")?.let(::parseCoordinatePair)
        else -> null
    }

private fun parseOpenStreetMapLocation(
    page: String,
    query: String,
    fragment: String,
): SharedLocation? {
    val normalizedPage = page.lowercase(Locale.ROOT)
    val allowedPath =
        normalizedPage in OSM_STATIC_PATHS || OSM_OBJECT_PREFIXES.any { normalizedPage.startsWith(it) }
    if (!allowedPath) return null
    val mlat = queryParam(query, "mlat")
    val mlon = queryParam(query, "mlon")
    return if (mlat != null || mlon != null) {
        val lat = mlat?.let { parsePlainDecimal(it, MAX_LATITUDE) }
        val lon = mlon?.let { parsePlainDecimal(it, MAX_LONGITUDE) }
        if (lat != null && lon != null) {
            SharedLocation(latitude = lat, longitude = lon, accuracyMeters = null)
        } else {
            null
        }
    } else {
        queryParam(fragment, "map")?.let(::parseViewHash)
    }
}

private fun parseKagiLocation(
    page: String,
    query: String,
    fragment: String,
): SharedLocation? {
    val normalizedPage = page.lowercase(Locale.ROOT)
    val isMapsPage = normalizedPage == "maps" || normalizedPage.startsWith("maps/")
    if (!isMapsPage) return null
    return when {
        normalizedPage.startsWith(KAGI_PINS_PREFIX) -> parseKagiPin(page)
        else -> {
            val fromHash = parseViewHash(fragment)
            if (fromHash != null) {
                fromHash
            } else {
                val fromQuery = queryParam(query, "ll")?.let(::parseCoordinatePair)
                val isNullIsland = fromQuery != null && fromQuery.latitude == 0.0 && fromQuery.longitude == 0.0
                val isSearchPlaceholder = isNullIsland && queryParam(query, "q") != null
                if (isSearchPlaceholder) null else fromQuery
            }
        }
    }
}

private fun parseKagiPin(page: String): SharedLocation? {
    val pinSegment = page.substring(KAGI_PINS_PREFIX.length).substringBefore('/')
    val normalized = pinSegment.replace(PERCENT_COMMA, ",", ignoreCase = true)
    val firstComma = normalized.indexOf(',')
    if (firstComma < 0) return null
    val lat = parsePlainDecimal(normalized.substring(0, firstComma), MAX_LATITUDE)
    val lonRaw = normalized.substring(firstComma + 1).substringBefore(',')
    val lon = parsePlainDecimal(lonRaw, MAX_LONGITUDE)
    return if (lat != null && lon != null) {
        SharedLocation(latitude = lat, longitude = lon, accuracyMeters = null)
    } else {
        null
    }
}

private fun parseViewHash(raw: String): SharedLocation? {
    val view = raw.substringBefore('&')
    val parts = view.split('/')
    val zoom = parts.getOrNull(0)?.let { parsePlainDecimal(it, MAX_ZOOM) }?.takeIf { it >= 0.0 }
    val lat = parts.getOrNull(1)?.let { parsePlainDecimal(it, MAX_LATITUDE) }
    val lon = parts.getOrNull(2)?.let { parsePlainDecimal(it, MAX_LONGITUDE) }
    return if (zoom != null && lat != null && lon != null) {
        SharedLocation(latitude = lat, longitude = lon, accuracyMeters = null)
    } else {
        null
    }
}

private fun parseCoordinatePair(raw: String): SharedLocation? {
    val commaIndex = raw.indexOf(',')
    val split =
        if (commaIndex >= 0) {
            raw.substring(0, commaIndex) to raw.substring(commaIndex + 1)
        } else {
            val encodedIndex = raw.indexOf(PERCENT_COMMA, ignoreCase = true)
            if (encodedIndex >= 0) {
                raw.substring(0, encodedIndex) to raw.substring(encodedIndex + PERCENT_COMMA_LENGTH)
            } else {
                null
            }
        }
    val lat = split?.first?.let { parsePlainDecimal(it, MAX_LATITUDE) }
    val lon = split?.second?.let { parsePlainDecimal(it, MAX_LONGITUDE) }
    return if (lat != null && lon != null) {
        SharedLocation(latitude = lat, longitude = lon, accuracyMeters = null)
    } else {
        null
    }
}

private fun parsePlainDecimal(
    raw: String,
    limit: Double,
): Double? {
    val parsed =
        if (raw.length <= MAX_DECIMAL_LENGTH && PLAIN_DECIMAL_PATTERN.matches(raw)) {
            raw.toDoubleOrNull()
        } else {
            null
        }
    return parsed?.takeIf { it.isFinite() && abs(it) <= limit }?.let { if (it == 0.0) 0.0 else it }
}

private fun queryParam(
    query: String,
    name: String,
): String? {
    var result: String? = null
    if (query.isNotEmpty()) {
        for (part in query.split('&')) {
            val eqIndex = part.indexOf('=')
            if (eqIndex > 0 && result == null && part.substring(0, eqIndex).equals(name, ignoreCase = true)) {
                result = part.substring(eqIndex + 1)
            }
        }
    }
    return result
}
