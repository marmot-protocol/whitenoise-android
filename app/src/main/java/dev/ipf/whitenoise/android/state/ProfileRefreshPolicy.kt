package dev.ipf.whitenoise.android.state

/**
 * Freshness and backoff policy for passive kind-0 profile refreshes.
 *
 * Hydrated profiles already present in local storage are refreshed at most once per
 * [HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS], matching public event card author refreshes.
 * Missing profiles back off exponentially across [MISSING_PROFILE_BACKOFF_MILLIS] so
 * avatarless or unpublished pubkeys do not trigger relay queries every minute while newly
 * published profiles are still discovered promptly.
 */
internal object ProfileRefreshPolicy {
    const val HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS = 30L * 60L * 1_000L

    val MISSING_PROFILE_BACKOFF_MILLIS =
        longArrayOf(
            2L * 60L * 1_000L,
            5L * 60L * 1_000L,
            15L * 60L * 1_000L,
            30L * 60L * 1_000L,
        )

    /** Builds a [ProfileRefreshGate] configured with the default hydrated cooldown and missing-profile backoff. */
    fun createGate(isCurrent: (ProfileRefreshOwner) -> Boolean = { true }): ProfileRefreshGate =
        ProfileRefreshGate(
            retryCooldownMillis = MISSING_PROFILE_BACKOFF_MILLIS.first(),
            hydratedCooldownMillis = HYDRATED_PROFILE_REFRESH_COOLDOWN_MILLIS,
            missingBackoffMillis = MISSING_PROFILE_BACKOFF_MILLIS,
            isCurrent = isCurrent,
        )
}
