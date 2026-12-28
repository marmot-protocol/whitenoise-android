package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46PermissionsFfi
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.ui.onboarding.setup.isFreshSetupAttempt
import dev.ipf.whitenoise.android.ui.onboarding.setup.markPendingForAccount
import dev.ipf.whitenoise.android.ui.onboarding.setup.prepareBeforeCheckpointPersistence
import dev.ipf.whitenoise.android.ui.onboarding.setup.savedSelectedRelaysOnly
import dev.ipf.whitenoise.android.ui.onboarding.setup.setupOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How often the watcher re-reads MDK's local remote-signer status; the read does no network work. */
private const val REMOTE_SIGNER_STATUS_INTERVAL_MS = 2_000L

/**
 * Adopts a verified, Ready remote-signer session on [runtime] into MDK's durable interactive onboarding flow,
 * falling back to legacy [MarmotInterface.nip46Login] only on MDK's explicit legacy refusal
 * ([MarmotKitException.OnboardingActionUnavailable]). MDK persists the session's credentials; Android keeps only the
 * in-memory handle. [selectedRelaysOnly] keeps the account's setup off public indexers on either path.
 */
internal suspend fun WhiteNoiseAppState.loginWithRemoteSigner(
    session: Nip46SessionFfi,
    runtime: MarmotInterface,
    selectedRelaysOnly: Boolean = false,
    accountIdHex: String? = null,
) {
    val epoch = runtimeGeneration
    val selection = accountSession.handoff.capture()

    /** Cancels handoff once the runtime or active selection that started this pairing was replaced. */
    fun requireOwner() {
        val current =
            runtimeGeneration == epoch &&
                marmotOrNull() === runtime &&
                accountSession.handoff.isCurrent(selection)
        if (!current) throw CancellationException("Remote signer owner was replaced")
    }
    val started = beginRemoteSignerOnboarding(session, runtime, selectedRelaysOnly, accountIdHex, ::requireOwner)
    if (started != null) {
        val (snapshot, replaceSavedDiscovery) = started
        adoptRemoteSignerSession(runtime, snapshot.accountIdHex, session)
        requireOwner()
        accountSetup.open(snapshot, runtime, epoch, replaceSavedDiscovery) {
            accountSession.handoff.isCurrent(selection)
        }
        return
    }
    val summary = loginRemoteSignerFallback(session, runtime, selectedRelaysOnly, ::requireOwner)
    adoptRemoteSignerSession(runtime, summary.accountIdHex, session)
    if (activateImportedIdentity(summary, runtime, epoch, selection) == IdentityImportOutcome.SavedNotOpened) {
        presentImportedIdentitySaved()
    }
}

/**
 * Enters MDK's interactive onboarding for [session] with the [selectedRelaysOnly] choice, returning null only on
 * MDK's explicit legacy refusal.
 */
private suspend fun WhiteNoiseAppState.beginRemoteSignerOnboarding(
    session: Nip46SessionFfi,
    runtime: MarmotInterface,
    selectedRelaysOnly: Boolean,
    accountIdHex: String?,
    requireOwner: () -> Unit,
): Pair<OnboardingSnapshotFfi, Boolean>? =
    try {
        withAccountLifetime {
            requireOwner()
            accountSetup.prepareBeforeCheckpointPersistence()
            // Once MDK may persist the checkpoint, cancellation must not skip publishing it as pending.
            withContext(NonCancellable) {
                val (snapshot, replaceSavedDiscovery) =
                    withContext(Dispatchers.IO) {
                        val preRestricted =
                            !selectedRelaysOnly && accountIdHex != null && runtime.savedSelectedRelaysOnly(accountIdHex)
                        val options =
                            setupOptions(selectedRelaysOnly, restrictDiscovery = selectedRelaysOnly || preRestricted)
                        val started = runtime.beginNip46Onboarding(session, options)
                        val savedRestricted =
                            selectedRelaysOnly ||
                                preRestricted ||
                                runtime.savedSelectedRelaysOnly(started.accountIdHex)
                        val shouldReplace = selectedRelaysOnly || (savedRestricted && started.isFreshSetupAttempt())
                        started to shouldReplace
                    }
                accountSetup.markPendingForAccount(snapshot.accountIdHex)
                snapshot to replaceSavedDiscovery
            }
        }
    } catch (_: MarmotKitException.OnboardingActionUnavailable) {
        null
    }

/**
 * Compatibility login, with the [selectedRelaysOnly] choice, for pre-interactive remote-signer accounts after MDK
 * explicitly refuses staged setup.
 */
private suspend fun WhiteNoiseAppState.loginRemoteSignerFallback(
    session: Nip46SessionFfi,
    runtime: MarmotInterface,
    selectedRelaysOnly: Boolean,
    requireOwner: () -> Unit,
): AccountSummaryFfi =
    withAccountLifetime {
        requireOwner()
        withContext(Dispatchers.IO) {
            runtime.nip46Login(
                session,
                whiteNoiseNip65Relays,
                MarmotClient.bootstrapRelays,
                whiteNoiseInboxRelays,
                selectedRelaysOnly,
            )
        }
    }

/** Persists the non-secret remote-signer marker and attaches [session] only while [runtime] is still live. */
private suspend fun WhiteNoiseAppState.adoptRemoteSignerSession(
    runtime: MarmotInterface,
    accountIdHex: String,
    session: Nip46SessionFfi,
) {
    val adopted =
        withContext(NonCancellable + Dispatchers.IO) {
            rememberRemoteSignerAccount(accountIdHex, remote = true)
            // A runtime replaced while login ran owns its own handles; this session belongs to the old one.
            if (marmotOrNull() === runtime) {
                remoteSigners.adopt(runtime, accountIdHex, session)
                true
            } else {
                false
            }
        }
    if (adopted && marmotOrNull() === runtime) watchRemoteSigners()
}

/**
 * Drops any in-memory remote-signer handle for [accountRefOrHex] on [runtime] after MDK's setup cancellation
 * or recovery erased its local pairing, leaving non-remote accounts untouched.
 */
internal fun WhiteNoiseAppState.markRemoteSignerPairingEndedIfPresent(
    runtime: MarmotInterface,
    accountRefOrHex: String,
) {
    if (marmotOrNull() !== runtime) return
    val accountIdHex = accounts.firstOrNull { it.label == accountRefOrHex }?.accountIdHex ?: accountRefOrHex
    if (remoteSigners.status(accountIdHex) != null || remoteSigners.session(runtime, accountIdHex) != null) {
        remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.PairingEnded)
    }
}

/**
 * Reconnects [accountIdHex]'s signer in the background; the watcher shows the outcome. An account whose session
 * could not be resumed tries MDK's resume again first.
 */
internal fun WhiteNoiseAppState.reconnectRemoteSigner(accountIdHex: String) {
    val runtime = marmotOrNull() ?: return
    launchMutation {
        if (marmotOrNull() !== runtime) return@launchMutation
        if (remoteSigners.session(runtime, accountIdHex) == null) {
            resumeRemoteSigner(runtime, accountRefFor(accountIdHex), accountIdHex)
        }
        if (marmotOrNull() !== runtime) return@launchMutation
        val session = remoteSigners.session(runtime, accountIdHex) ?: return@launchMutation
        runCatchingCancellable { session.connect() }
            .onFailure { appStateDebug { "remote signer reconnect failed: ${it.readableMessage()}" } }
        remoteSigners.refresh()
        watchRemoteSigners()
    }
}

/** Approves the exact reviewed grant set for [accountIdHex], then reconnects so signing resumes. */
internal suspend fun WhiteNoiseAppState.approveRemoteSignerPermissions(
    accountIdHex: String,
    reviewed: Nip46PermissionsFfi,
) {
    val session = remoteSigners.session(accountIdHex) ?: return
    try {
        session.approvePermissions(reviewed.version, reviewed.grants)
        session.connect()
    } finally {
        remoteSigners.refresh()
    }
}

/** Records the grant snapshot the user is about to review for [accountIdHex]. */
internal fun WhiteNoiseAppState.reviewRemoteSignerPermissions(accountIdHex: String): Nip46PermissionsFfi? =
    remoteSigners.session(accountIdHex)?.reviewPermissions()

/** Acknowledges the signer's browser approval for [requestId]; the signer's own reply still completes the request. */
internal fun WhiteNoiseAppState.completeRemoteSignerApproval(
    accountIdHex: String,
    requestId: String,
) {
    val session = remoteSigners.session(accountIdHex) ?: return
    runCatchingCancellable { session.completeAuth(requestId) }
        .onFailure { appStateDebug { "remote signer approval was stale: ${it.readableMessage()}" } }
    remoteSigners.refresh()
}

/**
 * Ends this device's pairing for [accountIdHex] and keeps the account. A retry of local removal uses MDK's
 * local-only API. MDK can also remove a persisted connection that could not be restored on startup.
 */
internal suspend fun WhiteNoiseAppState.disconnectRemoteSigner(accountIdHex: String) {
    val runtime = marmotOrNull() ?: return
    val session = remoteSigners.session(runtime, accountIdHex)
    val health = remoteSigners.status(accountIdHex)?.health?.takeIf { it.canDisconnect } ?: return

    fun stillOwnsSession() = marmotOrNull() === runtime && remoteSigners.session(runtime, accountIdHex) === session

    // MDK binds logout to this session. Its network deadline must not hold up other account work.
    val logout =
        session?.takeUnless { health == RemoteSignerHealth.DisconnectIncomplete }?.let {
            runCatchingCancellable { it.logout() }
        }
    withAccountLifetime {
        val canRemoveLocally = remoteSigners.status(accountIdHex)?.health?.canDisconnect == true
        if (!stillOwnsSession() || (logout == null && !canRemoveLocally)) return@withAccountLifetime

        val result = logout ?: runCatchingCancellable { runtime.nip46Remove(accountRefFor(accountIdHex)) }
        if (!stillOwnsSession()) return@withAccountLifetime
        if (result.isSuccess || session?.status()?.toAccountStatus()?.health == RemoteSignerHealth.PairingEnded) {
            remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.PairingEnded)
        } else if (session == null) {
            remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.DisconnectIncomplete)
        } else {
            remoteSigners.refresh()
        }
    }
}

/** Keeps the account-scoped signer statuses current while any remote-signer account exists in this runtime. */
internal fun WhiteNoiseAppState.watchRemoteSigners() {
    if (remoteSigners.watcher?.isActive == true) return
    remoteSigners.watcher =
        mutationsScope.launch(Dispatchers.Default) {
            // Refresh only. Startup and session registration manage runtime ownership.
            while (isActive && remoteSigners.hasSessions) {
                // Sleeps while no screen shows a signer status; MDK's status is local, so a late read loses nothing.
                remoteSigners.observers.first { it > 0 }
                runCatchingCancellable { remoteSigners.refresh() }
                delay(REMOTE_SIGNER_STATUS_INTERVAL_MS)
            }
        }
}
