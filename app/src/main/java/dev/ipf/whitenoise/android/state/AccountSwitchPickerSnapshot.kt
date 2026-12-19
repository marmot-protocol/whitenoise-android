package dev.ipf.whitenoise.android.state

import java.util.Locale

/** The prepared snapshot, with picker profiles refreshed for edits that landed during activation. */
internal fun WhiteNoiseAppState.pickerSnapshot(prep: PreparedAccountSessionActivation): AccountSwitchLocalSnapshot? {
    val snapshot = prep.snapshot ?: return null
    return latestPickerProfiles(snapshot)
}

/** Drops the previous account's in-memory media, caches and notification settings at publication. */
internal fun WhiteNoiseAppState.clearPreviousAccountState(preserveRetainedAccountRef: String? = null) {
    clearInMemoryMediaCaches(preserveRetainedAccountRef = preserveRetainedAccountRef)
    clearCrossAccountCaches()
    notificationDelivery.localNotificationSettings = null
}

/** An authoritative profile edit can land while rows, avatars or shortcut removal are pending. */
internal fun WhiteNoiseAppState.latestPickerProfiles(snapshot: AccountSwitchLocalSnapshot): AccountSwitchLocalSnapshot {
    val revisions = snapshot.pickerRevisions
    if (revisions.isEmpty() || revisions.all { (id, revision) -> profileAccountRevisionForCompose(id) == revision }) {
        return snapshot
    }
    val profiles =
        snapshot.profiles.mapNotNull { seed ->
            val id = seed.accountIdHex
            val revision = revisions[id.lowercase(Locale.ROOT)]
            if (revision == null || profileAccountRevisionForCompose(id) == revision) {
                seed
            } else {
                // A save can invalidate the cache before the replacement arrives. Leave that slot
                // for normal refresh instead of reinstalling the previous name and picture.
                userProfileCached(id)?.let { accountSwitchProfileSeed(id, it, null) }
            }
        }
    return snapshot.copy(profiles = profiles)
}
