package dev.ipf.whitenoise.android.state

/**
 * Injectable persistence seam retained for lifecycle-state tests. Production
 * passes a no-op implementation because MDK owns durable message drafts.
 *
 * Split out from [DraftStore] so the in-memory cache can be unit-tested
 * without an Android `SharedPreferences` instance.
 */
internal interface DraftPersistence {
    /** Reads all persisted draft blobs keyed by `(accountRef, groupIdHex)`. */
    fun read(): Map<String, String>

    /** Persists or removes [value] for [key]. */
    fun write(
        key: String,
        value: String?,
    )

    /** Flushes any coalesced persistence writes. */
    fun flush() = Unit
}

/** No-op persistence implementation used in production where MDK owns durable drafts. */
internal object NoOpDraftPersistence : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** Immutable per-account fence captured before an asynchronous MDK summary read. */
internal data class DraftSummaryRefreshSnapshot(
    val accountRef: String,
    internal val fingerprintsByGroup: Map<String, DraftSummaryFingerprint>,
)

/** State that determines whether a summary result is still safe to apply for one draft. */
internal data class DraftSummaryFingerprint(
    val visibleDraftedAtSeconds: Long?,
    val authoritativeDraftedAtSeconds: Long?,
    val hasLocalContent: Boolean,
    val hiddenForPendingSend: Boolean,
)
