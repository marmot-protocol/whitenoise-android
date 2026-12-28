package dev.ipf.whitenoise.android.state

import java.util.Locale

private const val ACCOUNT_ID_HEX_LENGTH = 64

/** Validates a public-key seed and returns the sole canonical key used for default pseudonyms. */
internal fun canonicalAccountIdHexOrNull(raw: String): String? =
    raw
        .trim()
        .takeIf { value ->
            value.length == ACCOUNT_ID_HEX_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }?.lowercase(Locale.ROOT)

/** Bounded, account-scoped memo of default profile names, keyed only by canonical public-key hex. */
internal class DefaultPseudonymCache(
    registry: ScopedCacheRegistry,
    maxEntries: Int = BoundedNpubCache.DEFAULT_MAX_ENTRIES,
) {
    private val entries =
        ScopedCache<String, String>(registry, "default-profile-pseudonyms", maxEntries)

    /** Looks up a validated key, accepting uppercase and surrounding whitespace at the reader boundary. */
    fun get(accountIdHex: String): String? = canonicalAccountIdHexOrNull(accountIdHex)?.let { entries[it] }

    /** Publishes a changed name only while the caller's account lifetime is current. */
    fun putIfCurrent(
        accountIdHex: String,
        pseudonym: String,
        isCurrent: () -> Boolean,
    ): Boolean {
        val canonical = canonicalAccountIdHexOrNull(accountIdHex) ?: return false
        return synchronized(entries.lock) {
            if (!isCurrent() || entries[canonical] == pseudonym) {
                false
            } else {
                entries.put(canonical, pseudonym)
                true
            }
        }
    }

    /** Drops memoized names at an explicit reset; registry resets also clear this cache. */
    fun clear() = entries.clear()
}

/** Reads only the cache, observing the account revision and scheduling an off-main warm on a miss. */
internal fun AppProfilePresentations.cachedDefaultPseudonym(accountIdHex: String): String? {
    val canonical = canonicalAccountIdHexOrNull(accountIdHex) ?: return null
    profileAccountRevisionForCompose(canonical)
    return peekDefaultPseudonym(canonical)
}

/** Cache-only lookup for callers already observing a revision; schedules no profile fetch. */
internal fun AppProfilePresentations.peekDefaultPseudonym(accountIdHex: String): String? {
    val canonical = canonicalAccountIdHexOrNull(accountIdHex) ?: return null
    return defaultPseudonyms.get(canonical).also {
        if (it == null) scheduleNpubWarm(canonical, includeDefaultPseudonym = true)
    }
}

/** Pure cache-only unnamed person title; callers own off-main warming through materialization or pre-warms. */
internal fun AppProfilePresentations.cachedUnnamedTitle(accountIdHex: String): String {
    val canonical = canonicalAccountIdHexOrNull(accountIdHex)
    if (canonical != null) {
        profileAccountRevisionForCompose(canonical)
        defaultPseudonyms.get(canonical)?.let { return it }
    }
    return cachedShortNpubOrUnknown(accountIdHex)
}

/** Profile-sheet access to the shared cache-only generated-name reader. */
internal fun WhiteNoiseAppState.defaultPseudonymOrNull(id: String): String? = profiles.cachedDefaultPseudonym(id)

/**
 * [WhiteNoiseAppState.displayName] without its generated or key fallbacks: a nickname, hinted, published or local
 * account name, or null when only a generated name or the key could label [accountIdHex].
 */
internal fun WhiteNoiseAppState.authoredDisplayNameOrNull(accountIdHex: String): String? =
    contactNickname(accountIdHex) ?: networkDisplayNameOrNull(accountIdHex)

/**
 * Publishes a runtime through [assign] before a [coldAttach] refreshes every profile revision on Main, so name
 * readers that ran without a runtime recompose against the attached runtime and warm their generated names.
 */
internal inline fun AppProfilePresentations.attachRuntime(
    coldAttach: Boolean,
    assign: () -> Unit,
) {
    assign()
    if (coldAttach) {
        revisions.postToMain {
            if (hasMarmotRuntime()) revisions.invalidateAll(resetRetainedAvatars = false)
        }
    }
}

/** Publishes the runtime for external-tree invites and refreshes profile revisions on cold attach. */
internal fun WhiteNoiseAppState.publishMarmotRuntimeWithProfileAttach(
    coldAttach: Boolean,
    assign: () -> Unit,
) = publishExternalTreeInviteRuntime { profiles.attachRuntime(coldAttach = coldAttach, assign = assign) }
