package dev.ipf.whitenoise.android.state

/**
 * The four kinds of media a bubble can carry. Each call site already knows
 * its own type (image bubble -> [Image], voice bubble -> [Audio], etc.), so
 * the gate is passed the literal type rather than re-deriving it from MIME.
 */
enum class MediaAutoDownloadType(
    val preferenceKey: String,
) {
    Image("image"),
    Audio("audio"),
    Video("video"),
    Document("document"),
    ;

    companion object {
        fun fromKey(key: String?): MediaAutoDownloadType? = entries.firstOrNull { it.preferenceKey == key }
    }
}

/** Raw platform signals. Keep Metered for runtime and saver checks even on cellular. */
enum class MediaAutoDownloadNetwork(
    val preferenceKey: String,
) {
    WiFi("wifi"),
    Mobile("mobile"),
    Roaming("roaming"),
    Metered("metered"),
    ;

    companion object {
        fun fromKey(key: String?): MediaAutoDownloadNetwork? = entries.firstOrNull { it.preferenceKey == key }

        /**
         * Pure mapping from a live connection's transport/capability flags to
         * every condition it matches. Extracting the flags from
         * `NetworkCapabilities` (an Android type) stays in [networkTypesFor];
         * this keeps the fan-out rules — cellular implies Mobile and, when
         * roaming, Roaming; metered stacks on either transport — unit-testable
         * on the JVM. Empty means no/unknown connection, which
         * [MediaAutoDownloadMatrix.shouldAutoDownload] treats as "do not
         * auto-download".
         */
        fun matching(
            hasWifiTransport: Boolean,
            hasCellularTransport: Boolean,
            isRoaming: Boolean,
            isMetered: Boolean,
        ): Set<MediaAutoDownloadNetwork> =
            buildSet {
                if (hasWifiTransport) add(WiFi)
                if (hasCellularTransport) {
                    add(Mobile)
                    if (isRoaming) add(Roaming)
                }
                if (isMetered) add(Metered)
            }
    }
}

/**
 * Pure, immutable representation of the 4x4 per-type, per-network media
 * auto-download matrix (issue #407). Holds only the set of enabled
 * `(type, network)` cells; everything else is derived.
 *
 * No Android APIs are referenced here beyond serializing to/from a plain
 * String, so the decision logic is unit-testable on the JVM. Network
 * *detection* lives in [WhiteNoiseAppState] (it needs a `Context`); this
 * type just answers "given these active networks, should we auto-download?".
 */
data class MediaAutoDownloadMatrix(
    private val enabled: Set<Pair<MediaAutoDownloadType, MediaAutoDownloadNetwork>>,
    private val unmeteredOnly: Set<Pair<MediaAutoDownloadType, MediaAutoDownloadNetwork>> = emptySet(),
    private val unknownMeteredOnly: Set<MediaAutoDownloadType> = emptySet(),
) {
    fun isEnabled(
        type: MediaAutoDownloadType,
        network: MediaAutoDownloadNetwork,
    ): Boolean = (type to network) in enabled || (network == MediaAutoDownloadNetwork.Metered && excludesHotspots(type))

    /**
     * Returns a new matrix with the `(type, network)` cell toggled on/off.
     * The receiver is never mutated.
     */
    fun withToggle(
        type: MediaAutoDownloadType,
        network: MediaAutoDownloadNetwork,
        on: Boolean,
    ): MediaAutoDownloadMatrix {
        val cell = type to network
        if (on == isEnabled(type, network)) return this
        val inherited =
            if (network == MediaAutoDownloadNetwork.Metered) unknownMeteredOnly - type else unknownMeteredOnly
        val next = if (on) enabled + cell else enabled - cell
        return MediaAutoDownloadMatrix(next, unmeteredOnly - cell, inherited)
    }

    /** A customized older switch may allow only free cellular connections until explicitly edited. */
    internal fun requiresUnmetered(
        type: MediaAutoDownloadType,
        network: MediaAutoDownloadNetwork,
    ): Boolean = (type to network) in unmeteredOnly

    /**
     * Choose one row per transport. A VPN exposing both transports must allow both possible routes.
     * A route with no transport label requires an explicit metered opt-in, never the mobile default.
     */
    fun shouldAutoDownload(
        type: MediaAutoDownloadType,
        activeNetworks: Set<MediaAutoDownloadNetwork>,
    ): Boolean {
        val mobile = MediaAutoDownloadNetwork.Mobile in activeNetworks
        val wifi = MediaAutoDownloadNetwork.WiFi in activeNetworks
        val roaming = MediaAutoDownloadNetwork.Roaming in activeNetworks
        val metered = MediaAutoDownloadNetwork.Metered in activeNetworks
        if (!mobile && (!wifi || roaming)) {
            return activeNetworks == setOf(MediaAutoDownloadNetwork.Metered) &&
                isEnabled(type, MediaAutoDownloadNetwork.Metered)
        }
        val wifiRow = if (metered) MediaAutoDownloadNetwork.Metered else MediaAutoDownloadNetwork.WiFi
        val wifiAllowed = isEnabled(type, wifiRow) && !(metered && excludesHotspots(type))
        return (!mobile || allowsCellular(type, roaming, metered)) && (!wifi || wifiAllowed)
    }

    /** Apply legacy cost restrictions only to the specific cellular row they belonged to. */
    private fun allowsCellular(
        type: MediaAutoDownloadType,
        roaming: Boolean,
        metered: Boolean,
    ): Boolean {
        val cellularRow = if (roaming) MediaAutoDownloadNetwork.Roaming else MediaAutoDownloadNetwork.Mobile
        return isEnabled(type, cellularRow) && !(metered && requiresUnmetered(type, cellularRow))
    }

    /** A former metered opt-in did not authorize a hotspot when Wi-Fi was explicitly disabled. */
    internal fun excludesHotspots(type: MediaAutoDownloadType): Boolean = type in unknownMeteredOnly

    /**
     * Serializes the enabled cells to a flat, order-stable String for
     * SharedPreferences. Round-trips with [fromPreference]. Cells are encoded
     * as `type:network` pairs joined by `,`.
     */
    fun toPreference(): String =
        MediaAutoDownloadType.entries
            .flatMap { type ->
                MediaAutoDownloadNetwork.entries.mapNotNull { network ->
                    if (network == MediaAutoDownloadNetwork.Metered && type in unknownMeteredOnly) {
                        return@mapNotNull "${type.preferenceKey}:$UNKNOWN_METERED"
                    }
                    if (!isEnabled(type, network)) return@mapNotNull null
                    val suffix = if (requiresUnmetered(type, network)) UNMETERED_SUFFIX else ""
                    "${type.preferenceKey}:${network.preferenceKey}$suffix"
                }
            }.joinToString(",")

    companion object {
        private const val UNKNOWN_METERED = "unknown_metered"
        private const val UNMETERED_SUFFIX = "_unmetered"

        /** Cellular admits images and audio. Roaming and metered Wi-Fi require separate consent. */
        val DEFAULT: MediaAutoDownloadMatrix =
            MediaAutoDownloadMatrix(
                buildSet {
                    add(MediaAutoDownloadType.Image to MediaAutoDownloadNetwork.WiFi)
                    add(MediaAutoDownloadType.Audio to MediaAutoDownloadNetwork.WiFi)
                    add(MediaAutoDownloadType.Video to MediaAutoDownloadNetwork.WiFi)

                    add(MediaAutoDownloadType.Image to MediaAutoDownloadNetwork.Mobile)
                    add(MediaAutoDownloadType.Audio to MediaAutoDownloadNetwork.Mobile)
                },
            )

        /**
         * The pre-#2699 default, which enabled `Image × Metered`.
         *
         * Only a stored matrix still exactly equal to this one is migrated to [DEFAULT]: anything
         * else is a configuration its account's owner arrived at, including a deliberate metered
         * opt-in that happens to reproduce these cells after the migration has run once.
         */
        val LEGACY_METERED_IMAGE_DEFAULT: MediaAutoDownloadMatrix =
            DEFAULT.withToggle(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, on = true)

        /**
         * Inverse of [toPreference]. Unknown/garbage cells are skipped rather
         * than throwing; a fully unparseable value yields an empty (all-OFF)
         * matrix. Callers that want defaults for a never-seen account should
         * branch on key presence before calling this (see [WhiteNoiseAppState]).
         */
        fun fromPreference(value: String?): MediaAutoDownloadMatrix {
            if (value.isNullOrBlank()) return MediaAutoDownloadMatrix(emptySet())
            val limited = mutableSetOf<Pair<MediaAutoDownloadType, MediaAutoDownloadNetwork>>()
            val inherited = mutableSetOf<MediaAutoDownloadType>()
            val cells =
                value
                    .split(",")
                    .mapNotNull { token ->
                        val parts = token.trim().split(":")
                        if (parts.size != 2) return@mapNotNull null
                        val type = MediaAutoDownloadType.fromKey(parts[0]) ?: return@mapNotNull null
                        if (parts[1] == UNKNOWN_METERED) {
                            inherited.add(type)
                            return@mapNotNull null
                        }
                        val key = parts[1].removeSuffix(UNMETERED_SUFFIX)
                        val network = MediaAutoDownloadNetwork.fromKey(key) ?: return@mapNotNull null
                        if (key != parts[1]) limited.add(type to network)
                        type to network
                    }.toSet()
            return MediaAutoDownloadMatrix(cells, limited, inherited)
        }
    }
}
