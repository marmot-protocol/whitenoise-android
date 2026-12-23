package dev.ipf.whitenoise.android.state

/**
 * The "Delete for me" list for one conversation in tests, failing loudly when the store cannot be read. Production
 * code has no such accessor and must handle an unreadable store through [hiddenMessageIdsInGroupOrNull] (#5909).
 */
internal fun WhiteNoiseAppState.hiddenMessageIdsInGroup(
    accountRef: String?,
    groupIdHex: String,
): Set<String> = checkNotNull(hiddenMessageIdsInGroupOrNull(accountRef, groupIdHex)) { "store unreadable" }
