package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpController
import dev.ipf.whitenoise.android.ui.onboarding.SignUpOwner
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpStage
import dev.ipf.whitenoise.android.ui.onboarding.profileMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Binds the process-owned profile form to native account creation and publication.
 * Private account activation, privacy configuration and phase mutation stay owned by AppState.
 */
@Suppress("TooManyFunctions") // These routes share one native identity qualification and lifetime owner.
internal class AppProfileSignUp(
    private val appState: WhiteNoiseAppState,
    private val activateCreatedIdentity: suspend (AccountSummaryFfi, Boolean, () -> Boolean) -> Long,
    private val configurePrivacyRuntime: suspend () -> Unit,
    private val warmProfile: (String) -> Unit,
    private val markReady: () -> Unit,
) {
    private val directIdentityQualification = IdentityPolicyQualification()
    private val firstRunIdentityQualification = IdentityPolicyQualification()
    private val profileIdentityCoordinator = SignUpIdentityCoordinator()

    /** Only offer creation choices while the next first-run attempt can still use them. */
    val firstRunCreationPending: Boolean get() = firstRunIdentityQualification.awaitingAcceptance

    private data class CreatingRuntime(
        val native: dev.ipf.marmotkit.MarmotInterface,
        val epoch: Int,
        val initialProfile: UserProfileMetadataFfi? = null,
        val acceptedSelection: Long? = null,
    )

    private val creatingRuntimes = java.util.IdentityHashMap<AccountSummaryFfi, CreatingRuntime>()

    private fun ownsCreatingRuntime(summary: AccountSummaryFfi): Boolean {
        val owner = creatingRuntimes[summary] ?: return false
        return appState.runtimeGeneration == owner.epoch && appState.marmotOrNull() === owner.native
    }

    private fun currentOwner(accountRef: String? = appState.activeAccountRef) =
        SignUpOwner(
            runtime = appState.runtimeGeneration,
            accountRef = accountRef,
            selection = appState.accountSwitchHandoff.capture(),
            native = appState.marmotOrNull(),
        )

    /**
     * Creates under the captured runtime and selection; a form [initialProfile] is the first published profile.
     * [selectedRelaysOnly] is the person's choice to keep the new account off public indexers.
     */
    private suspend fun createOwnedIdentity(
        expectedOwner: SignUpOwner,
        initialProfile: UserProfileMetadataFfi? = null,
        selectedRelaysOnly: Boolean = false,
    ): AccountSummaryFfi {
        val runtime = expectedOwner.native ?: throw CancellationException("Creating runtime was closed")
        val owner = CreatingRuntime(runtime, expectedOwner.runtime)
        return appState.withCurrentAccountLifetime {
            if (!expectedOwner.sameSelectionAs(currentOwner())) {
                throw CancellationException("Creating runtime was replaced")
            }
            val knownAccounts = appState.accounts.mapTo(HashSet(), AccountSummaryFfi::label)
            val receipt =
                initialProfile?.let { appState.marmotIo { createNamedIdentity(initialProfile, selectedRelaysOnly) } }
            val created =
                receipt?.account ?: appState.marmotIo { createIdentityWithBootstrapRelays(selectedRelaysOnly) }
            created.requireNewAccount(knownAccounts).also {
                creatingRuntimes[it] = owner.copy(initialProfile = receipt?.profile)
                // Sign up made this key here and nowhere else, so Chats reminds the user to save it (#4279).
                appState.privateKeyReminders.recordSignUp(it.accountIdHex)
            }
        }
    }

    private suspend fun qualifyOwnedIdentity(
        summary: AccountSummaryFfi,
        firstRunNickname: String? = null,
    ) = appState.withAccountLifetime {
        if (!ownsCreatingRuntime(summary)) {
            throw CancellationException("Creating runtime was replaced")
        }
        // Failure may arrive while creation still owns the lifetime. Retry will reconcile the durable receipt.
        if (appState.nativeStart.hasReturned() && appState.nativeStart.result().isFailure) {
            throw CancellationException("Creating runtime failed to start")
        }
        if (firstRunNickname != null) appState.firstRunChats.recordCreated(summary.label, firstRunNickname)
        appState.marmotIo { enforceAppOwnedAttachmentAcquisitionPolicy(listOf(summary.label)) }
    }

    /** Accepted native receipt survives recreation; only this adapter can replace it. */
    var pending by mutableStateOf<SignUpController?>(null)
        private set

    /**
     * An accepted but unfinished form remains visible even after bootstrap resumes Ready. A failed startup shows its
     * error and Retry instead, because no account can be created without a runtime.
     */
    val forPresentation: SignUpController?
        get() = pending?.takeIf { it.canPresent() && appState.phase !is AppPhase.Failed }

    /**
     * Opens a draft without native work, preserving busy or still-owned existing attempts. Every creation attempt the
     * draft makes, retries included, carries [selectedRelaysOnly].
     */
    fun begin(selectedRelaysOnly: Boolean = false) {
        val existing = pending
        if (existing != null && (existing.stage.busy || existing.canPresent())) return
        pending =
            SignUpController(
                scope = appState.mutationsScope,
                currentOwner = { currentOwner() },
                ownerAvailable = ::ownerAvailable,
                create = { owner, profile ->
                    runCatchingCancellable {
                        profileIdentityCoordinator.createOrReuse(owner, { reconcileRetiredIdentity(it, owner) }) {
                            createOwnedIdentity(owner, profile, selectedRelaysOnly)
                        }
                    }.onFailure {
                        appState.presentFailure(R.string.toast_couldnt_create_identity, "IDENTITY_CREATE", it)
                    }.getOrThrow()
                },
                hasPendingIdentityReceipt = profileIdentityCoordinator::hasPendingReceipt,
                qualify = { account ->
                    runCatchingCancellable {
                        qualifyOwnedIdentity(account)
                    }.onFailure {
                        appState.presentFailure(R.string.toast_couldnt_create_identity, "IDENTITY_CREATE", it)
                    }.getOrThrow()
                },
                accept = ::accept,
                finish = ::finish,
            )
    }

    /** A new form may create again after the replacement runtime has published the durable inventory. */
    private suspend fun reconcileRetiredIdentity(
        account: AccountSummaryFfi,
        owner: SignUpOwner,
    ) = appState.withCurrentAccountLifetime {
        if (!owner.sameSelectionAs(currentOwner())) {
            throw CancellationException("Sign-up owner was replaced")
        }
        // This read also applies the attachment policy to any committed account the old runtime left behind.
        appState.refreshUntilAccountSnapshotAccepted()
        creatingRuntimes.remove(account)
        Unit
    }

    /**
     * Creates a policy-qualified identity for the legacy no-profile action without duplicating a retained receipt.
     * [selectedRelaysOnly] keeps the new account off public indexers.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun createIdentityWithoutProfile(selectedRelaysOnly: Boolean = false) {
        val requestedOwner = currentOwner()
        var acceptedSelection: Long? = null
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val summary =
                directIdentityQualification.createQualifyAndAccept(
                    create = { createOwnedIdentity(requestedOwner, selectedRelaysOnly = selectedRelaysOnly) },
                    qualify = { account ->
                        qualifyOwnedIdentity(account)
                    },
                    accept = { summary ->
                        if (!appState.accountSwitchHandoff.isCurrent(requestedOwner.selection)) {
                            throw kotlinx.coroutines.CancellationException("Identity creation superseded")
                        }
                        acceptedSelection = activateCreatedIdentity(summary, false) { ownsCreatingRuntime(summary) }
                    },
                )
            if (!ownsAcceptedIdentity(summary, requestedOwner, acceptedSelection)) return
            markReady()
            appState.presentTransient(R.string.toast_identity_created)
            appStateDebug { "identity engine setup returned in ${SystemClock.elapsedRealtime() - startedAt}ms" }
            launchIdentityPostCreateWarmup(summary)
        } catch (error: Throwable) {
            rethrowIfCancellation(error)
            appState.presentFailure(R.string.toast_couldnt_create_identity, "IDENTITY_CREATE", error)
        }
    }

    /**
     * Uses the same native setup boundary as sign-up, without opening the profile form. [selectedRelaysOnly] keeps
     * the new account off public indexers.
     */
    suspend fun createFirstRunIdentity(
        nickname: String,
        selectedRelaysOnly: Boolean = false,
    ) {
        val owner = currentOwner(accountRef = null)
        val profile = SignUpProfileDraft(name = nickname, about = "").profileMetadata(picture = null)
        val summary =
            firstRunIdentityQualification.createQualifyAndAccept(
                create = { createOwnedIdentity(owner, profile, selectedRelaysOnly) },
                qualify = { account -> qualifyOwnedIdentity(account, nickname) },
                accept = { account ->
                    if (!appState.accountSwitchHandoff.isCurrent(owner.selection) || !ownerAvailable()) {
                        throw CancellationException("Identity creation superseded")
                    }
                    activateCreatedIdentity(account, true) { ownsCreatingRuntime(account) }
                },
            )
        launchIdentityPostCreateWarmup(summary)
    }

    /** How long one wait for relay setup lasts before the setup is restarted; tests shorten it. */
    internal var setupWaitTimeoutMillis = ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS

    /** Publishes what a closed form left over, and restarts a setup that stalled, whichever account is active. */
    val delivery =
        SignUpProfileDelivery(appState.mutationsScope, appState.preferences, DeliveryBackend()) { accountId ->
            val form = pending
            form != null && form.stage.busy && form.acceptedIdentity?.accountIdHex.equals(accountId, ignoreCase = true)
        }

    /**
     * Publish the selection and its reminder together before cancelling the previous profile's link. Only the
     * accepted form can supply this draft. The image stays in memory until delivery takes over after cancellation.
     */
    suspend fun persistCreatedSelection(summary: AccountSummaryFfi) {
        val edit = appState.preferences.edit().putString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, summary.label)
        val draft = pending?.takeIf { it.stage.busy && it.acceptedIdentity === summary }?.draft
        val initial = creatingRuntimes[summary]?.initialProfile
        if (draft != null && SignUpProfileDelivery.recordUnpublished(edit, summary, draft, initial)) {
            withContext(Dispatchers.IO) {
                if (!edit.commit()) appStateDebug { "Unable to persist the sign-up profile reminder" }
            }
        } else {
            edit.apply()
        }
    }

    private inner class DeliveryBackend : SignUpProfileBackend {
        /** Whether [account] is still signed in on this device. */
        override fun holds(account: AccountSummaryFfi): Boolean {
            val stored = appState.accounts.find { it.label == account.label }
            return stored != null && !stored.signedOut
        }

        /**
         * Reads readiness without holding the account lifetime. MDK resumes background setup only from `start()`,
         * which also replaces MDK's product worker and records one more AppStart telemetry sample that is not a cold
         * start.
         */
        override suspend fun awaitSetup(
            account: AccountSummaryFfi,
            restart: Boolean,
        ) {
            val resume: (suspend () -> Unit)? = if (restart) suspend { appState.marmotIo { start() } } else null
            awaitAccountNetworkReady(account.label, setupWaitTimeoutMillis, resume) { ref ->
                awaitTurn(account)
                appState.marmotIo { accountSetupReadiness(ref) }
            }
        }

        /** Uploads the photo for [account] and returns its address. */
        override suspend fun upload(
            account: AccountSummaryFfi,
            photo: ImageUploadDraft,
        ): String {
            awaitTurn(account)
            return appState.marmotTransfer { uploadProfileImage(account.label, photo.plaintext, photo.mediaType, null) }
        }

        /** Publishes on the relays of [account] and refreshes shown profiles, taking turns with Edit Profile. */
        override suspend fun updateProfile(
            account: AccountSummaryFfi,
            change: (UserProfileMetadataFfi?) -> UserProfileMetadataFfi?,
        ) {
            awaitTurn(account)
            appState.profileSave.exclusively(account.accountIdHex) {
                val changed = change(appState.marmotIo { userProfile(account.accountIdHex) })
                if (changed != null) {
                    awaitTurn(account)
                    appState.marmotIo { publishUserProfileUsingAccountRelays(account.label, changed) }
                    appState.profiles.notifyProfilesChanged()
                }
            }
        }

        /** Nothing new starts while an account is being signed out or wiped, nor for [account] once it is gone. */
        private suspend fun awaitTurn(account: AccountSummaryFfi) {
            snapshotFlow { ownerAvailable() }.first { it }
            check(holds(account)) { "The account left this device" }
        }
    }

    /** Teardown and retained-account reactivation cannot acquire the profile form's ownership. */
    private fun ownerAvailable(): Boolean {
        val tearingDown = appState.signOutInProgress || appState.wipeInProgress
        return !tearingDown && appState.retainedAccountReactivationRef == null
    }

    /** A late creation is refreshed into the account list without stealing the selected identity. */
    private suspend fun accept(
        summary: AccountSummaryFfi,
        @Suppress("UNUSED_PARAMETER") controllerOwner: SignUpOwner,
    ): Boolean =
        profileIdentityCoordinator.reconcile(summary) { creationOwner ->
            if (creationOwner.sameSelectionAs(currentOwner()) && ownsCreatingRuntime(summary) && ownerAvailable()) {
                val selection = activateCreatedIdentity(summary, false) { ownsCreatingRuntime(summary) }
                val receipt = checkNotNull(creatingRuntimes[summary])
                creatingRuntimes[summary] = receipt.copy(acceptedSelection = selection)
                SignUpIdentityReconciliation(receiptHandled = true, activated = true)
            } else {
                appState.refreshAccounts()
                SignUpIdentityReconciliation(receiptHandled = true, activated = false)
            }
        }

    /** Delivery belongs to the accepted account in the original runtime, independent of form visibility. */
    private fun canDeliver(
        summary: AccountSummaryFfi,
        owner: SignUpOwner,
    ): Boolean {
        val current = currentOwner()
        return current.sameRuntimeAs(owner) && current.accountRef == summary.label && ownerAvailable()
    }

    /** Link cancellation can suspend after publication, while a terminal startup failure retires this selection. */
    private fun ownsAcceptedIdentity(
        summary: AccountSummaryFfi,
        owner: SignUpOwner,
        selection: Long?,
    ): Boolean =
        canDeliver(summary, owner) &&
            appState.accountSwitchHandoff.capture() == selection &&
            !appState.accountSetup.blockedUntilRetry

    /**
     * Link cancellation may outlast startup and even Retry. Delivery stays with the accepted account,
     * but only the original selection can finish the form and replace the current screen.
     */
    private fun finish(
        summary: AccountSummaryFfi,
        owner: SignUpOwner,
        draft: SignUpProfileDraft,
    ): Boolean {
        val receipt = creatingRuntimes[summary] ?: return false
        val selection = receipt.acceptedSelection ?: return false
        val finishForm = ownsAcceptedIdentity(summary, owner, selection)
        if (finishForm) {
            markReady()
            appState.presentTransient(R.string.toast_identity_created)
            launchIdentityPostCreateWarmup(summary)
        } else if (!canDeliver(summary, owner)) {
            return false
        }
        delivery.start(summary, draft, receipt.initialProfile ?: draft.profileMetadata(picture = null))
        return finishForm
    }

    /** Discards unsubmitted or stale presentation without pretending native accepted work was undone. */
    fun dismiss(): Boolean {
        val controller = pending ?: return true
        val discarded = controller.stage == SignUpStage.OwnerChanged || controller.discardUnsubmitted()
        if (discarded) pending = null
        return discarded
    }

    /** Enriches an accepted identity through the same best-effort, account-scoped legacy warmup. */
    fun launchIdentityPostCreateWarmup(summary: AccountSummaryFfi) {
        appState.mutationsScope.launch {
            runBestEffortPostCommitSteps(
                steps =
                    listOf(
                        "refresh-accounts" to { appState.refreshAccounts() },
                        "configure-privacy-runtime" to {
                            if (appState.activeAccountRef == summary.label) configurePrivacyRuntime()
                        },
                        "refresh-notification-settings" to {
                            if (appState.activeAccountRef == summary.label) appState.refreshLocalNotificationSettings()
                        },
                        "warm-profile" to {
                            if (appState.activeAccountRef == summary.label) warmProfile(summary.accountIdHex)
                        },
                        "sync-push-registration" to {
                            if (appState.activeAccountRef == summary.label) {
                                appState.syncNativePushRegistrationIfEnabled()
                            }
                        },
                    ),
                onFailure = { step, error ->
                    appStateDebug(error) {
                        val detail = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                        "post-create $step failed: $detail"
                    }
                },
            )
        }
    }
}

/**
 * MDK coalesces generated creation onto any account whose setup is still unfinished. Never adopt, activate
 * or rename an account this app already lists as though it were new; iOS guards the same way. An earlier
 * attempt's half-created account is refused too once the list includes it; MDK finishes it in the background,
 * and the next attempt after that creates normally.
 */
private fun AccountSummaryFfi.requireNewAccount(knownAccounts: Set<String>): AccountSummaryFfi {
    if (label in knownAccounts) throw MarmotKitException.AccountSetupRetryRequired()
    return this
}
