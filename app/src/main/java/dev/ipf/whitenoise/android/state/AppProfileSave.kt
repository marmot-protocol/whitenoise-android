package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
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
    val owner: ProfileSaveOwner,
    val confirmed: ProfileEditDraft,
    val draft: ProfileEditDraft?,
    val pending: Boolean,
)

/** Owns the editable profile's transient draft across Settings destinations for one account session. */
internal class AppProfileSave(
    private val appState: WhiteNoiseAppState,
    private val runtime: () -> AppMarmotRuntime?,
) {
    private var lifetime by mutableLongStateOf(0L)
    private var current by mutableStateOf<ProfileSavePresentation?>(null)
    private var failureNotice: ToastMessage? = null

    /** One at a time per account: every profile change that reads the profile and publishes a new one. */
    val publications = KeyedMutexPool()

    val owner: ProfileSaveOwner?
        get() {
            val account = appState.activeAccount ?: return null
            return ProfileSaveOwner(account.label, account.accountIdHex, appState.runtimeGeneration, lifetime)
        }

    val presentation: ProfileSavePresentation?
        get() = current?.takeIf { it.owner == owner }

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
        val submission = ProfileSavePresentation(intent.owner, confirmed, draft, pending = true)
        current = submission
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
        if (startedFrom != null && current === startedFrom) {
            val draft = startedFrom.draft?.mergeUntouchedFields(startedFrom.confirmed, confirmed)
            current = startedFrom.copy(confirmed = confirmed, draft = draft)
        }
    }

    /** Explicitly backing out of Edit discards the recovered draft. */
    fun discardRejectedDraft() {
        val rejected = presentation?.takeUnless { it.pending } ?: return
        current = rejected.copy(draft = null)
    }

    /** Retires the whole session before another account or runtime can claim the UI. */
    fun clear() {
        lifetime++
        current = null
        failureNotice?.let(appState::clearToast)
        failureNotice = null
    }

    private fun owns(expected: ProfileSaveOwner): Boolean =
        owner == expected &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress

    private fun canDispatch(intent: ProfileSaveIntent): Boolean =
        owns(intent.owner) && runtime() === intent.runtime && appState.accountSwitchHandoff.isCurrent(intent.selection)

    private suspend fun settle(
        intent: ProfileSaveIntent,
        submission: ProfileSavePresentation,
        metadata: UserProfileMetadataFfi,
        publishOverride: (suspend (UserProfileMetadataFfi) -> UserProfileMetadataFfi?)?,
    ) {
        val result =
            runCatchingCancellable(onCancellation = {
                if (current === submission) current = submission.copy(pending = false)
            }) {
                exclusively(intent.owner.accountId) {
                    when {
                        !canDispatch(intent) -> null
                        publishOverride != null -> publishOverride(metadata)?.let { ProfilePublication(it, null) }
                        else -> appState.publishProfileEdit(intent, submission, metadata) { canDispatch(intent) }
                    }
                }
            }
        if (current !== submission || owner != intent.owner || runtime() !== intent.runtime) return
        val accepted = result.getOrNull()
        current =
            if (accepted != null) {
                submission.copy(confirmed = profileEditDraft(accepted.metadata), draft = null, pending = false)
            } else {
                submission.copy(pending = false)
            }
        if (owns(intent.owner)) reportSettlement(result)
    }

    /** Reports the result of an owned save and tracks its failure notice for retry or retirement. */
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
): T = publications.withLock(accountIdHex.lowercase(Locale.ROOT), change)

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
    if (!lookUpMissingProfile(intent.owner, canDispatch)) return null
    val latest = marmotIo { userProfile(intent.owner.accountId) }
    val merged = latest?.let { submission.draft?.metadataOver(submission.confirmed, it) } ?: metadata
    val published = publishOwnProfile(intent.owner.account, merged) { this === intent.runtime?.marmot && canDispatch() }
    val changedPhoto = submission.draft?.picture != submission.confirmed.picture
    if (published != null && changedPhoto) signUpProfileDelivery.dropPhoto(intent.owner.accountId)
    return published
}

/**
 * Looks up the profile of [owner]'s account when it is not cached, because a sign-in can end before it was found and
 * saving without it would blank its other fields. It asks the discovery relays sign-in uses and the account's own, in
 * the batches a relay list refresh makes, until one finds the profile. Each batch can take several seconds, so it
 * stops between them and returns false once the save is no longer [current].
 *
 * Returns true when the profile is cached or no relay that answered has it, and throws when it is still missing and a
 * whole batch gave no answer. MarmotKit does not report a relay that stays silent while another in its batch answers,
 * so a profile held only by silent relays counts as missing here.
 */
private suspend fun WhiteNoiseAppState.lookUpMissingProfile(
    owner: ProfileSaveOwner,
    current: () -> Boolean,
): Boolean =
    marmotIo {
        if (userProfile(owner.accountId) != null) return@marmotIo true
        val relays = MarmotClient.discoveryRelays + accountNip65Relays(owner.account)
        val batches = relayListRefreshBatches(classifyRelayEndpoints(relays))
        check(batches.isNotEmpty()) { "No relay can be asked for the profile" }
        var failure: Throwable? = null
        for (batch in batches) {
            if (!current()) return@marmotIo false
            val lookup = runCatchingCancellable { refreshProfile(owner.accountId, batch) }
            if (userProfile(owner.accountId) != null) return@marmotIo true
            failure = lookup.exceptionOrNull() ?: failure
        }
        failure?.let { throw it }
        true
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
