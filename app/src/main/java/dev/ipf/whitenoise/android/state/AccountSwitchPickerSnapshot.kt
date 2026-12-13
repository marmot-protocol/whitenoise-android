package dev.ipf.whitenoise.android.state

import java.util.Locale

/** The prepared snapshot, with picker profiles refreshed for edits that landed during activation. */
internal fun WhiteNoiseAppState.pickerSnapshot(prep: PreparedAccountSessionActivation): AccountSwitchLocalSnapshot? {
    val snapshot = prep.snapshot ?: return null
    return latestPickerProfiles(snapshot)
}

/** Drops the previous account's in-memory media, caches and notification settings at publication. */
internal fun WhiteNoiseAppState.clearPreviousAccountState() {
    clearInMemoryMediaCaches()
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
        snapshot.profiles.map { seed ->
            val id = seed.accountIdHex
            val revision = revisions[id.lowercase(Locale.ROOT)]
            val changed = revision != null && profileAccountRevisionForCompose(id) != revision
            val newer = if (changed) userProfileCached(id) else null
            newer?.let { accountSwitchProfileSeed(id, it, null) } ?: seed
        }
    return snapshot.copy(profiles = profiles)
}
