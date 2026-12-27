package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.core.applyAppNetworkPolicy
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostr.NostrEventVerifier
import dev.ipf.whitenoise.android.core.nostr.NostrRelayQueryClient
import dev.ipf.whitenoise.android.core.nostr.NostrRelayTimeoutException
import dev.ipf.whitenoise.android.core.nostr.limitNostrRelayMessages
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val KIND_ZAPSTORE_RELEASE = 30063

internal data class ZapstoreIncrementalRelease(
    val latest: ZapstoreLatestRelease?,
    val knownVersions: Set<String>,
    val maxCreatedAtSec: Long?,
)

class ZapstoreReleaseClient internal constructor(
    private val httpClient: WebSocket.Factory,
    private val relayUrl: String,
    private val publisherPubkey: String = ZAPSTORE_PUBLISHER_PUBKEY,
    private val verifyEvent: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
) {
    constructor() : this(defaultHttpClient(), ZAPSTORE_RELAY, ZAPSTORE_PUBLISHER_PUBKEY)

    private val relayQueryClient = NostrRelayQueryClient(httpClient, maxConcurrentSockets = 1)

    /** Runs a full Zapstore release check for [appId] and returns the highest verified release. */
    suspend fun fetchLatest(
        appId: String = AppUpdateConstants.WHITENOISE_ZAPSTORE_APP_ID,
        installedVersion: String? = null,
    ): ZapstoreLatestRelease? =
        fetchLatestIncremental(
            appId = appId,
            installedVersion = installedVersion,
            sinceCreatedAtSec = null,
            knownVersions = emptySet(),
        ).latest

    /**
     * Fetches kind-30063 releases for [appId], optionally scoping the relay query with `since`
     * when [sinceCreatedAtSec] and [knownVersions] were already verified on an earlier check.
     */
    internal suspend fun fetchLatestIncremental(
        appId: String = AppUpdateConstants.WHITENOISE_ZAPSTORE_APP_ID,
        installedVersion: String? = null,
        sinceCreatedAtSec: Long? = null,
        knownVersions: Set<String> = emptySet(),
    ): ZapstoreIncrementalRelease {
        val incrementalSince = sinceCreatedAtSec?.takeIf { it > 0L && knownVersions.isNotEmpty() }
        val events = fetchAppReleaseEvents(appId, incrementalSince)
        val verified =
            events.mapNotNull { event ->
                ZapstoreEvents.latestReleaseVersion(event, appId, publisherPubkey, verifyEvent)?.let { version ->
                    version to event.createdAt
                }
            }
        val mergedVersions =
            buildSet {
                if (incrementalSince != null) addAll(knownVersions)
                verified.forEach { (version, _) -> add(version) }
            }
        val maxCreatedAt =
            sequenceOf(incrementalSince)
                .plus(verified.asSequence().map { it.second })
                .filterNotNull()
                .maxOrNull()
        val latestVersion = mergedVersions.maxWithOrNull { a, b -> CalVer.compare(a, b) }
        val latest =
            latestVersion?.let { version ->
                val releasesBehind = installedVersion?.let { CalVer.releasesBehind(it, mergedVersions) }
                ZapstoreLatestRelease(version = version, releasesBehind = releasesBehind)
            }
        return ZapstoreIncrementalRelease(
            latest = latest,
            knownVersions = mergedVersions,
            maxCreatedAtSec = maxCreatedAt,
        )
    }

    /** Queries the Zapstore relay for kind-30063 events for [appId], optionally bounded by [sinceCreatedAtSec]. */
    private suspend fun fetchAppReleaseEvents(
        appId: String,
        sinceCreatedAtSec: Long? = null,
    ): List<NostrEvent> = fetchEvents(appReleaseEventsFilter(appId, sinceCreatedAtSec), FETCH_TIMEOUT_MS)

    /** Builds the Nostr REQ filter for kind-30063 release events with an optional inclusive `since` bound. */
    private fun appReleaseEventsFilter(
        appId: String,
        sinceCreatedAtSec: Long? = null,
    ): JSONObject =
        JSONObject()
            .put("kinds", JSONArray().put(KIND_ZAPSTORE_RELEASE))
            .put("authors", JSONArray().put(publisherPubkey))
            .put("#i", JSONArray().put(appId))
            .put("limit", RELEASE_QUERY_LIMIT)
            .apply {
                if (sinceCreatedAtSec != null && sinceCreatedAtSec > 0L) {
                    // Inclusive boundary ensures another release with the same 1-second timestamp is never skipped.
                    put("since", sinceCreatedAtSec)
                }
            }

    internal suspend fun fetchEvents(
        filter: JSONObject,
        timeoutMillis: Long = FETCH_TIMEOUT_MS,
    ): List<NostrEvent> =
        try {
            relayQueryClient
                .query(
                    relayUrls = listOf(relayUrl),
                    filter = filter,
                    timeoutMillis = timeoutMillis,
                    maxEvents = RELEASE_QUERY_LIMIT,
                ).events
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            throw IOException(
                if (error.hasRelayTimeoutCause()) {
                    "Zapstore relay request timed out"
                } else {
                    "Zapstore relay request failed"
                },
                error,
            )
        }

    companion object {
        const val ZAPSTORE_RELAY = "wss://relay.zapstore.dev"

        // Same Zapstore publisher key used by White Noise's canonical Zapstore
        // lookup; this is the trust anchor for signed app/release events.
        const val ZAPSTORE_PUBLISHER_PUBKEY = "75d737c3472471029c44876b330d2284288a42779b591a2ed4daa1c6c07efaf7"
        private const val FETCH_TIMEOUT_MS = 10_000L

        // Enough to cover an app's full kind-30063 release history in one query;
        // the newest is chosen by CalVer, so relay ordering does not matter.
        private const val RELEASE_QUERY_LIMIT = 50

        /** Build the guarded transport used by production release discovery. */
        internal fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .applyAppNetworkPolicy()
                .limitNostrRelayMessages()
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(10, TimeUnit.SECONDS)
                .build()
    }
}

private fun Throwable.hasRelayTimeoutCause(): Boolean = causes().any { it is NostrRelayTimeoutException }

private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }

internal object ZapstoreEvents {
    /**
     * Latest-release discovery: read the version from a kind-30063 release
     * event, trusting it only when signed by [publisherPubkey] and bound to
     * [appId]. Signature is the trust gate; app-binding stops another app's
     * release under the same publisher (e.g. Dark Matter) being read as this
     * app's.
     */
    fun latestReleaseVersion(
        event: NostrEvent,
        appId: String,
        publisherPubkey: String,
        verifyEvent: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
    ): String? {
        if (event.kind != KIND_ZAPSTORE_RELEASE || event.pubkey != publisherPubkey || !verifyEvent(event)) return null
        return releaseVersionForApp(event, appId)
    }

    /**
     * App-binding + version extraction without the signature gate, kept
     * separate so the live event shape — an `i` identifier tag plus an explicit
     * `version` tag, with the `d` tag `appId@version` as fallback — stays
     * unit-testable.
     */
    internal fun releaseVersionForApp(
        event: NostrEvent,
        appId: String,
    ): String? {
        val dTag = event.firstTagValue("d")
        val boundToApp = event.firstTagValue("i") == appId || dTag?.startsWith("$appId@") == true
        if (!boundToApp) return null
        val fromVersionTag = event.firstTagValue("version")?.let { ZapstoreAddress.asCalVerVersion(it) }
        return fromVersionTag ?: dTag?.let { ZapstoreAddress.versionFromReleaseDTag(it, appId) }
    }

    fun versionFromReleaseEvent(
        event: NostrEvent,
        appId: String,
        publisherPubkey: String,
        releaseDTag: String,
        verifyEvent: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
    ): String? {
        val isRequestedRelease =
            event.kind == KIND_ZAPSTORE_RELEASE &&
                event.pubkey == publisherPubkey &&
                event.firstTagValue("d") == releaseDTag
        if (!isRequestedRelease || !verifyEvent(event)) return null
        return ZapstoreAddress.versionFromReleaseDTag(releaseDTag, appId)
    }
}

internal object ZapstoreAddress {
    private val calVerTagVersion = Regex("\\d+(?:\\.\\d+)*")

    fun asCalVerVersion(version: String): String? = version.takeIf(calVerTagVersion::matches)

    fun versionFromReleaseDTag(
        dTag: String,
        appId: String,
    ): String? {
        val version = dTag.removePrefix("$appId@").takeIf { it.length != dTag.length && it.isNotBlank() } ?: return null
        return version.takeIf(calVerTagVersion::matches)
    }
}
