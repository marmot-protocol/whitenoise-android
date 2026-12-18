package dev.ipf.whitenoise.android.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Resolves a NIP-05 internet identifier (`<local>@<domain>`) to a Nostr public
 * key (64-char lowercase hex) by fetching the domain's
 * `/.well-known/nostr.json?name=<local>` document, per NIP-05.
 *
 * Security posture mirrors [dev.ipf.whitenoise.android.media.ImageSearchClient]: the
 * domain comes from untrusted, user-pasted input, so this is an SSRF vector.
 * We therefore:
 *  - force HTTPS (a NIP-05 well-known doc is always HTTPS),
 *  - reject URL delimiters in the domain, including explicit ports (NIP-05
 *    well-known is served on the implicit default HTTPS port),
 *  - reject private / loopback / link-local hosts via [HostSafety] at the
 *    initial host AND at every redirect hop, checking BOTH the literal host
 *    string and every DNS-resolved address (so a public hostname that resolves
 *    to a private IP — DNS rebinding — is rejected before openConnection),
 *  - follow redirects manually with a bounded hop count (the platform's
 *    auto-follow would silently chase an https→http downgrade or a
 *    public→private hop),
 *  - bound the response body so a hostile endpoint can't exhaust memory,
 *  - dispatch all blocking network work to [Dispatchers.IO] so callers can
 *    invoke from a Main-bound coroutine without janking.
 *
 * Only the local part is validated against the response and only an exact,
 * case-insensitive name match yields a key. A successful resolve returns the
 * lowercase hex pubkey; every failure (malformed input, network error, missing
 * or malformed document, no matching name, non-hex value) returns null.
 */
object Nip05Resolver {
    // <local>@<domain>, no whitespace or extra '@'. The domain's DNS-label
    // shape is validated separately before it is interpolated into a URL.
    private val INTERNET_IDENTIFIER = Regex("^([^@\\s]+)@([^@\\s]+)$")
    private val HEX_PUBKEY = Regex("^[0-9a-fA-F]{64}$")

    // NIP-05 local parts are restricted to a-z, 0-9, '-', '_', '.'. We accept
    // case-insensitively and lowercase before querying, matching how clients
    // canonicalise the name. A local part outside this set can't be a NIP-05
    // identifier, so we reject rather than send it upstream.
    private val LOCAL_PART = Regex("^[a-z0-9._-]+$")

    // A well-known nostr.json is a small JSON map; 1 MiB is generous headroom.
    private const val MAX_BODY_BYTES = 1 * 1024 * 1024

    private const val DEFAULT_TIMEOUT_MILLIS = 12_000

    private val lookupCache = DirectoryLookupCache<String>()

    /**
     * Resolve [identifier] (`<local>@<domain>`) to a lowercase hex pubkey, or
     * null on any failure. Suspends on the IO dispatcher across all network
     * work.
     */
    suspend fun resolve(
        identifier: String,
        timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    ): String? =
        resolveWithCache(
            identifier = identifier,
            cache = lookupCache,
            fetchBody = { url -> httpGetString(url, timeoutMillis) },
        )

    /** Resolves [identifier] through [cache] using [fetchBody], leaving transient fetch failures uncached. */
    internal suspend fun resolveWithCache(
        identifier: String,
        cache: DirectoryLookupCache<String>,
        fetchBody: suspend (URL) -> String?,
    ): String? =
        withContext(Dispatchers.IO) {
            val match = INTERNET_IDENTIFIER.matchEntire(identifier.trim()) ?: return@withContext null
            val local = match.groupValues[1].lowercase(Locale.ROOT)
            val domain = match.groupValues[2].lowercase(Locale.ROOT)
            if (!LOCAL_PART.matches(local)) return@withContext null
            val url = buildUrl(local, domain) ?: return@withContext null
            val outcome =
                cache.getOrResolve("$local@$domain") {
                    val body = fetchBody(url) ?: return@getOrResolve DirectoryLookupOutcome.TransientFailure
                    decodePubkey(body, local)
                        ?.let { DirectoryLookupOutcome.Found(it) }
                        ?: DirectoryLookupOutcome.DefinitiveMissing
                }
            (outcome as? DirectoryLookupOutcome.Found)?.value
        }

    /** Returns a freshly cached hex pubkey for [identifier] without making any network request, or null on miss. */
    internal fun peekCached(identifier: String): String? {
        val match = INTERNET_IDENTIFIER.matchEntire(identifier.trim()) ?: return null
        val local = match.groupValues[1].lowercase(Locale.ROOT)
        val domain = match.groupValues[2].lowercase(Locale.ROOT)
        return if (LOCAL_PART.matches(local)) {
            (lookupCache.peek("$local@$domain") as? DirectoryLookupOutcome.Found)?.value
        } else {
            null
        }
    }

    /** Clears the process-wide NIP-05 lookup cache on sign-out or account wipe. */
    internal fun clearCache() {
        lookupCache.clear()
    }

    internal fun buildUrl(
        local: String,
        domain: String,
    ): URL? {
        if (!Lud16Address.isHostnameOnlyDomain(domain)) return null
        // Block obviously-private domains before issuing any request. A bare
        // hostname (the common case) passes this literal check and a DNS
        // rebinding attack is out of scope here, matching HostSafety's
        // documented contract.
        if (HostSafety.isPrivateOrLoopbackHost(domain)) return null
        val encodedName = URLEncoder.encode(local, "UTF-8")
        // The local part is already constrained to [a-z0-9._-] so this is a
        // plain query string; the domain is constrained to a public DNS-label
        // host before it reaches the URL authority, then re-validated as a real
        // host inside httpGetString.
        return runCatching { URL("https://$domain/.well-known/nostr.json?name=$encodedName") }.getOrNull()
    }

    /**
     * NIP-05 well-known fetch via the shared [SafeHttpsGet] (HTTPS-only,
     * default port, per-hop revalidation, bounded body). Returns the decoded
     * body (UTF-8) or null on any downgrade, private-host hop, oversize body,
     * or IO error.
     */
    private fun httpGetString(
        initial: URL,
        timeoutMillis: Int,
    ): String? =
        SafeHttpsGet.getUtf8(
            url = initial.toString(),
            maxBodyBytes = MAX_BODY_BYTES,
            connectTimeoutMillis = timeoutMillis,
            readTimeoutMillis = timeoutMillis,
            requestHeaders = mapOf("Accept" to "application/json"),
        )

    /**
     * Pull the hex pubkey for [local] out of a nostr.json body. The document
     * shape is `{"names": {"<name>": "<hexpubkey>", ...}}`; we match the name
     * case-insensitively (NIP-05 names are case-insensitive) and accept only a
     * 64-char hex value, returned lowercase.
     */
    private fun decodePubkey(
        body: String,
        local: String,
    ): String? {
        val names = runCatching { JSONObject(body).optJSONObject("names") }.getOrNull() ?: return null
        // Exact key first (the common case), then a case-insensitive scan since
        // a server may have published the name with different casing.
        val direct = names.optString(local, "")
        if (HEX_PUBKEY.matches(direct)) return direct.lowercase(Locale.ROOT)
        val keys = names.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!key.equals(local, ignoreCase = true)) continue
            val value = names.optString(key, "")
            if (HEX_PUBKEY.matches(value)) return value.lowercase(Locale.ROOT)
        }
        return null
    }
}
