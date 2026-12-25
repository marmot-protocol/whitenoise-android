package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.profile.ProfileEditDraft
import dev.ipf.whitenoise.android.ui.profile.profileEditDraft
import java.util.Locale

internal data class ProfileSaveOwner(
    val account: String,
    val accountId: String,
    val runtimeGeneration: Int,
    val lifetime: Long,
)

internal data class ProfileSaveIntent(
    val owner: ProfileSaveOwner,
    val runtime: AppMarmotRuntime?,
    val selection: Long,
)

internal data class ProfileSavePresentation(
    val confirmed: ProfileEditDraft,
    val draft: ProfileEditDraft?,
    val pending: Boolean,
)

/**
 * Owns each account's submitted profile draft across Settings destinations and account switches, until it is published,
 * discarded or its account leaves this device.
 */
internal class AppProfileSave(
    private val appState: WhiteNoiseAppState,
    private val runtime: () -> AppMarmotRuntime?,
) {
    private var lifetime by mutableLongStateOf(0L)

    /** The last save of each account, by [accountKey]. Only its own account is ever shown one. */
    val saves = mutableStateMapOf<String, ProfileSavePresentation>()
    private var failureNotice: ToastMessage? = null

    /** One at a time per account: every profile change that reads the profile and publishes a new one. */
    val publications = KeyedMutexPool()

    val owner: ProfileSaveOwner?
        get() {
            val account = appState.activeAccount ?: return null
            return ProfileSaveOwner(account.label, account.accountIdHex, appState.runtimeGeneration, lifetime)
        }

    val presentation: ProfileSavePresentation?
        get() = appState.activeAccount?.let { saves[accountKey(it.accountIdHex)] }

    /** Captures the account, runtime and user intent before any validation or dispatch can suspend. */
    fun capture(expectedOwner: ProfileSaveOwner?): ProfileSaveIntent? {
        val owned = expectedOwner?.takeIf(::owns) ?: return null
        val selection = appState.accountSwitchHandoff.captureForAccount(owned.account)
        if (selection == null) {
            reportRefused()
            return null
        }
        return ProfileSaveIntent(owned, runtime(), selection)
    }

    /** Shows the admitted draft immediately and gives the app scope ownership of the one native call. */
    fun submit(
        intent: ProfileSaveIntent,
        confirmed: ProfileEditDraft,
        draft: ProfileEditDraft,
        metadata: UserProfileMetadataFfi,
        publish: (suspend (UserProfileMetadataFfi) -> UserProfileMetadataFfi?)?,
    ): Boolean {
        if (presentation?.pending == true) return false
        if (!canDispatch(intent)) {
            if (owns(intent.owner)) reportRefused()
            return false
        }
        failureNotice?.let(appState::clearToast)
        failureNotice = null
        val submission = ProfileSavePresentation(confirmed, draft, pending = true)
        saves[accountKey(intent.owner.accountId)] = submission
        appState.launchMutation { settle(intent, submission, metadata, publish) }
        return true
    }

    /** A local read may refresh only the presentation it started from, outside an in-flight save. */
    fun acceptsLoad(
        owner: ProfileSaveOwner,
        startedFrom: ProfileSavePresentation?,
    ): Boolean = owns(owner) && presentation === startedFrom && startedFrom?.pending != true

    /** Refreshes the confirmed view while keeping any rejected draft available for Edit. */
    fun refresh(
        startedFrom: ProfileSavePresentation?,
        confirmed: ProfileEditDraft,
    ) {
        val account = appState.activeAccount?.accountIdHex ?: return
        if (startedFrom != null && presentation === startedFrom) {
            val draft = startedFrom.draft?.mergeUntouchedFields(startedFrom.confirmed, confirmed)
            saves[accountKey(account)] = startedFrom.copy(confirmed = confirmed, draft = draft)
        }
    }

    /** Explicitly backing out of Edit discards the recovered draft. */
    fun discardRejectedDraft() {
        val account = appState.activeAccount?.accountIdHex ?: return
        val rejected = presentation?.takeUnless { it.pending } ?: return
        saves[accountKey(account)] = rejected.copy(draft = null)
    }

    /** Retires the whole session before another account or runtime can claim the UI. Unpublished drafts stay. */
    fun clear() {
        lifetime++
        saves.values.removeAll { it.draft == null }
        failureNotice?.let(appState::clearToast)
        failureNotice = null
    }

    private fun owns(expected: ProfileSaveOwner): Boolean =
        owner == expected &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress

    private fun canDispatch(intent: ProfileSaveIntent): Boolean =
        owns(intent.owner) && runtime() === intent.runtime && appState.accountSwitchHandoff.isCurrent(intent.selection)

    /**
     * Publishes [submission] and records how it ended. A failure leaves the draft for its account, and nothing is said
     * while another account is active. A save that [forget] dropped is gone and does not come back.
     */
    private suspend fun settle(
        intent: ProfileSaveIntent,
        submission: ProfileSavePresentation,
        metadata: UserProfileMetadataFfi,
        publishOverride: (suspend (UserProfileMetadataFfi) -> UserProfileMetadataFfi?)?,
    ) {
        val key = accountKey(intent.owner.accountId)
        val result =
            runCatchingCancellable(onCancellation = {
                if (saves[key] === submission) saves[key] = submission.copy(pending = false)
            }) {
                exclusively(intent.owner.accountId) {
                    when {
                        !canDispatch(intent) -> null
                        publishOverride != null -> publishOverride(metadata)?.let { ProfilePublication(it, null) }
                        else -> appState.publishProfileEdit(intent, submission, metadata) { canDispatch(intent) }
                    }
                }
            }
        if (saves[key] !== submission) return
        val accepted = result.getOrNull()
        val shown = presentation === submission
        when {
            accepted == null -> saves[key] = submission.copy(pending = false)
            shown -> saves[key] = ProfileSavePresentation(profileEditDraft(accepted.metadata), null, pending = false)
            else -> saves.remove(key)
        }
        if (shown && !appState.signOutInProgress && !appState.wipeInProgress) reportSettlement(result)
    }

    /** Reports the result of the active account's save and tracks its failure notice for retry or retirement. */
    private fun reportSettlement(result: Result<ProfilePublication?>) {
        if (result.isSuccess && result.getOrNull() == null) {
            reportRefused()
        } else {
            appState.reportProfilePublication(result)
            if (result.isFailure) failureNotice = appState.toast
        }
    }

    /** Keeps save feedback on the current profile when a superseded request cannot publish. */
    private fun reportRefused() {
        appState.present(R.string.toast_couldnt_publish_profile)
        failureNotice = appState.toast
    }
}

internal data class ProfilePublication(
    val metadata: UserProfileMetadataFfi,
    val relayCount: Int?,
)

/**
 * Runs [change], which reads the profile of [accountIdHex] and publishes a new one, while no other profile change of
 * that account does. The whole profile is one record, so without this the later writer drops what the earlier one
 * published (#5935).
 */
internal suspend fun <T> AppProfileSave.exclusively(
    accountIdHex: String,
    change: suspend () -> T,
): T = publications.withLock(accountKey(accountIdHex), change)

/** Drops the draft of an account that signed out or was wiped, also from a save that still runs. */
internal fun AppProfileSave.forget(accountIdHex: String) {
    saves.remove(accountKey(accountIdHex))
}

private fun accountKey(accountIdHex: String) = accountIdHex.lowercase(Locale.ROOT)

/**
 * Publishes the fields the user changed over the profile as it is now, which can be newer than the editor's. A changed
 * or removed photo also replaces the one sign-up may still be uploading.
 */
private suspend fun WhiteNoiseAppState.publishProfileEdit(
    intent: ProfileSaveIntent,
    submission: ProfileSavePresentation,
    metadata: UserProfileMetadataFfi,
    canDispatch: () -> Boolean,
): ProfilePublication? {
    if (!refreshProfileBeforeSave(intent.owner, canDispatch)) return null
    val latest = marmotIo { userProfile(intent.owner.accountId) }
    val merged = latest?.let { submission.draft?.metadataOver(submission.confirmed, it) } ?: metadata
    val published = publishOwnProfile(intent.owner.account, merged) { this === intent.runtime?.marmot && canDispatch() }
    val changedPhoto = submission.draft?.picture != submission.confirmed.picture
    if (published != null && changedPhoto) signUpProfileDelivery.dropPhoto(intent.owner.accountId)
    return published
}

/**
 * Brings the stored profile of [owner]'s account up to date before an edit is laid over it, because the person may
 * have changed it in another app since it was stored. Returns false once the save is no longer [current], and throws
 * when nobody can say what is published now.
 */
private suspend fun WhiteNoiseAppState.refreshProfileBeforeSave(
    owner: ProfileSaveOwner,
    current: () -> Boolean,
): Boolean =
    marmotIo {
        val own = relayListRefreshBatches(classifyRelayEndpoints(accountNip65Relays(owner.account)))
        if (userProfile(owner.accountId) == null) {
            lookUpMissingProfile(owner, own, current)
        } else {
            refreshStoredProfile(owner, own, current)
        }
    }

/**
 * Asks every batch of the account's [own] relays, since any of them can hold the newest profile, and throws when none
 * answered: the stored copy can then be older than the published one. Other relays are not asked, because they can
 * hold an older copy too. An account without relays of its own keeps the stored profile.
 */
private suspend fun MarmotInterface.refreshStoredProfile(
    owner: ProfileSaveOwner,
    own: List<List<String>>,
    current: () -> Boolean,
): Boolean {
    var answered = own.isEmpty()
    var failure: Throwable? = null
    for (batch in own) {
        if (!current()) return false
        runCatchingCancellable { refreshProfile(owner.accountId, batch) }
            .onSuccess { answered = true }
            .onFailure { failure = it }
    }
    if (!answered) failure?.let { throw it }
    return true
}

/**
 * Looks up the profile of [owner]'s account when it is not cached, because a sign-in can end before it was found and
 * saving without it would blank its other fields. It asks the account's own relays, which hold its newest profile, and
 * then the discovery relays sign-in uses, in the batches a relay list refresh makes, until one finds the profile. Each
 * batch can take several seconds, so it stops between them and returns false once the save is no longer [current].
 *
 * Returns true when the profile was found or no relay that answered has it, and throws when it is still missing and a
 * whole batch gave no answer. When that batch is one of the account's own, the discovery relays are not asked: they
 * can hold an older copy, which would then replace the newer profile. The account's own relays never share a batch with
 * others, because MarmotKit does not report a relay that stays silent while another in its batch answers. A profile
 * held only by some silent relays of a batch that answered still counts as missing here.
 */
private suspend fun MarmotInterface.lookUpMissingProfile(
    owner: ProfileSaveOwner,
    own: List<List<String>>,
    current: () -> Boolean,
): Boolean {
    val discovery = relayListRefreshBatches(classifyRelayEndpoints(MarmotClient.discoveryRelays))
    val others = discovery.map { it - own.flatten().toSet() }.filter { it.isNotEmpty() }
    check(own.isNotEmpty() || others.isNotEmpty()) { "No relay can be asked for the profile" }
    for (batches in listOf(own, others)) {
        var failure: Throwable? = null
        for (batch in batches) {
            val wanted = current()
            val lookup = runCatchingCancellable { if (wanted) refreshProfile(owner.accountId, batch) }
            if (!wanted || userProfile(owner.accountId) != null) return wanted
            failure = lookup.exceptionOrNull() ?: failure
        }
        failure?.let { throw it }
    }
    return true
}

/** Reuses the SDK's profile relay selection and returns the metadata actually accepted by the native store. */
internal suspend fun WhiteNoiseAppState.publishOwnProfile(
    account: String,
    profile: UserProfileMetadataFfi,
    canPublish: MarmotInterface.() -> Boolean = { true },
): ProfilePublication? =
    marmotIo {
        if (!canPublish()) return@marmotIo null
        val relayLists = accountRelayLists(account)
        val profileRelays =
            accountNip65Relays(account).ifEmpty {
                relayLists.defaultRelays.ifEmpty { MarmotClient.bootstrapRelays }
            }
        val bootstrapRelays = relayLists.bootstrapRelays.ifEmpty { MarmotClient.bootstrapRelays }
        if (!canPublish()) return@marmotIo null
        val accepted = publishUserProfile(account, profile, profileRelays, bootstrapRelays)
        ProfilePublication(accepted, profileRelays.size)
    }

/** Preserves onboarding's Boolean result and existing publication feedback. */
internal suspend fun WhiteNoiseAppState.publishProfile(profile: UserProfileMetadataFfi): Boolean {
    val account = activeAccountRef ?: return false
    val result = runCatchingCancellable { publishOwnProfile(account, profile) }
    reportProfilePublication(result)
    return result.getOrNull() != null
}

private fun WhiteNoiseAppState.reportProfilePublication(result: Result<ProfilePublication?>) {
    result
        .onSuccess { publication ->
            val relayCount = publication?.relayCount ?: return@onSuccess
            profiles.notifyProfilesChanged()
            presentTransient(
                AppText.Resource(R.string.toast_profile_published),
                AppText.Plural(R.plurals.toast_profile_published_detail, relayCount),
            )
        }.onFailure { presentFailure(R.string.toast_couldnt_publish_profile, "PROFILE_PUBLISH", it) }
}
