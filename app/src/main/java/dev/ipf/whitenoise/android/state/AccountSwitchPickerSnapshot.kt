package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.ui.conversation.media.clearGiphyPictures
import java.util.Locale

/** The prepared snapshot, with picker profiles refreshed for edits that landed during activation. */
internal fun WhiteNoiseAppState.pickerSnapshot(prep: PreparedAccountSessionActivation): AccountSwitchLocalSnapshot? {
    val snapshot = prep.snapshot ?: return null
    return latestPickerProfiles(snapshot)
}

/** Drops the previous account's in-memory media, caches, handoffs and notification settings at publication. */
internal fun WhiteNoiseAppState.clearPreviousAccountState(preserveRetainedAccountRef: String? = null) {
    attachmentHandoffs.retireAccountsExcept(preserveRetainedAccountRef)
    clearGiphyPictures()
    clearInMemoryMediaCaches(preserveRetainedAccountRef = preserveRetainedAccountRef)
    clearCrossAccountCaches(interactiveSwitch = true)
    notificationDelivery.localNotificationSettings = null
}

/** Retires prior-account handoffs and clears in-memory and cross-account caches when activating a new identity. */
internal fun WhiteNoiseAppState.clearStateForCreatedIdentity(newAccountRef: String) {
    attachmentHandoffs.retireAccountsExcept(newAccountRef)
    clearGiphyPictures()
    clearInMemoryMediaCaches()
    clearCrossAccountCaches()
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

/** Records one account-switch preload stage against the shared performance trace. */
internal fun WhiteNoiseAppState.recordAccountSwitchPreloadStage(
    accountRef: String,
    stage: String,
    rowCount: Int,
) = performanceTrace.recordAccountSwitchPreloadStage(accountRef, stage, rowCount)

/** Records the identity-state counts observed on an account-switch local snapshot. */
internal fun WhiteNoiseAppState.recordAccountSwitchIdentityState(
    accountRef: String,
    snapshot: AccountSwitchLocalSnapshot,
) = performanceTrace.recordAccountSwitchIdentityState(accountRef, snapshot)

/** Records that the target account's local chat rows reached the UI layer. */
internal fun WhiteNoiseAppState.recordAccountSwitchLocalRowsReady(
    accountRef: String,
    rowCount: Int,
) = performanceTrace.recordAccountSwitchLocalRowsReady(accountRef, rowCount)

/** Records startup avatar decode counts for performance tracing. */
internal fun WhiteNoiseAppState.recordStartupAvatarPreparation(
    renderableAssets: Int,
    decodedAssets: Int,
) = performanceTrace.recordStartupAvatarPreparation(renderableAssets, decodedAssets)

/** Records that member-derived local chat-list metadata finished preparing for [accountRef]. */
internal fun WhiteNoiseAppState.recordAccountSwitchMemberDerivedLocalReady(
    accountRef: String,
    rowCount: Int,
) = performanceTrace.recordAccountSwitchMemberDerivedLocalReady(accountRef, rowCount)

/** Records one named milestone marker on the active account-switch performance trace. */
internal fun WhiteNoiseAppState.recordAccountSwitchMark(
    stage: String,
    accountRef: String? = null,
) = performanceTrace.recordAccountSwitchMark(stage, accountRef)
