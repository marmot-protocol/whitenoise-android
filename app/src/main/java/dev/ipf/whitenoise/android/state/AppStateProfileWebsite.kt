package dev.ipf.whitenoise.android.state

/**
 * The cached kind-0 `website` for [accountIdHex] (#5564), read through MDK's read-only
 * accessor on the Marmot IO dispatcher. Local directory state only: no relay fetch, and
 * null when MDK holds no website string for this account.
 */
internal suspend fun WhiteNoiseAppState.loadProfileWebsite(accountIdHex: String): String? =
    marmotIo(MarmotTraceSection.PROFILE_READ) { userProfileWebsite(accountIdHex) }
