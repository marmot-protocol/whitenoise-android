@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.amber.PendingSignerBinding
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Re-install the NIP-55 signer callback for every external-signing account
 * after an engine (re)start. MDK persists only the account pubkey for these
 * accounts, so the `ExternalAccountSignerFfi` must be re-registered before
 * any signing happens. Best-effort per account: a failure (e.g. Amber
 * uninstalled) is logged and leaves the account intact rather than aborting
 * bootstrap; that account's signing will later surface a typed error.
 *
 * MDK restores remote-signer (NIP-46) sessions itself during start. Those accounts are claimed first and never
 * get an Amber callback, because registering one would replace the restored remote signer.
 */
internal suspend fun WhiteNoiseAppState.reregisterExternalSigners() {
    val externalAccounts = accounts.filter { it.externalSigning && !it.unlinked }
    if (externalAccounts.isEmpty()) {
        marmotOrNull()?.let(remoteSigners::retainRuntime)
        migrateLegacyAmberBindingsSafely(emptyList())
        return
    }
    val remote = restoreRemoteSignerAccounts(externalAccounts)
    val amberAccounts = externalAccounts.filter { it.accountIdHex !in remote }
    migrateLegacyAmberBindingsSafely(amberAccounts.map(AccountSummaryFfi::accountIdHex))
    if (amberAccounts.isEmpty()) return
    coroutineScope {
        amberAccounts
            .map { account ->
                async {
                    runCatchingCancellable {
                        marmotIo {
                            registerExternalSigner(account.label, amberSigner.buildSigner(account.accountIdHex))
                        }
                    }.onFailure {
                        val label = account.label.take(8)
                        appStateDebug(it) { "external signer re-register failed for $label: ${it.readableMessage()}" }
                    }
                }
            }.awaitAll()
    }
}

private suspend fun WhiteNoiseAppState.migrateLegacyAmberBindingsSafely(amberAccountPubkeys: List<String>) {
    runCatchingCancellable {
        withContext(Dispatchers.IO) {
            Nip55.migrateLegacySignerBindings(appContext, amberAccountPubkeys)
        }
    }.onFailure {
        appStateDebug(it) { "legacy external signer migration failed: ${it.readableMessage()}" }
    }
}

/** Ephemeral binding lease held during setup reconnect until cryptographic proof-of-possession succeeds (#5126). */
internal interface SetupSignerReconnectLease {
    /** Commits an unpinned signer binding only after cryptographic signing proof succeeds. */
    fun commitIfVerified() = Unit

    /** Disarms any ephemeral pending binding on completion, failure, or cancellation. */
    fun disarm() = Unit

    data object NoOp : SetupSignerReconnectLease
}

/**
 * Reattaches the signer an interrupted external setup needs. A remote-signer account reconnects its MDK session;
 * any other external account targets its existing verified signer binding directly and never persists a new pin
 * until cryptographic proof-of-possession succeeds (#5126).
 */
internal suspend fun WhiteNoiseAppState.reconnectSetupSigner(
    runtime: MarmotInterface,
    account: String,
    isMountCurrent: () -> Boolean,
    requestPublicKey: (targetPackage: String?, expectedCertificatePin: String?) -> AmberPublicKeyResult = {
        targetPackage,
        expectedPin,
        ->
        if (targetPackage != null) {
            amberSigner.requestPublicKey(targetPackage, expectedPin)
        } else {
            amberPublicKeyRequest()
        }
    },
): SetupSignerReconnectLease {
    fun requireMount() {
        if (!isMountCurrent() || marmot() !== runtime) throw CancellationException("Setup mount was replaced")
    }
    requireMount()
    if (remoteSigners.session(runtime, account) == null && remoteSigners.status(account) != null) {
        resumeRemoteSigner(runtime, accountRefFor(account), account)
    }
    requireMount()
    val session = remoteSigners.session(runtime, account)
    // An unresolved remote-signer account never falls back to Amber, which would replace its signer.
    check(session != null || remoteSigners.status(account) == null) { "Remote signer session is unavailable" }
    return if (session != null) {
        withAccountLifetime {
            requireMount()
            session.connect()
        }
        SetupSignerReconnectLease.NoOp
    } else {
        reconnectAmberSetupSigner(runtime, account, ::requireMount, requestPublicKey)
    }
}

private suspend fun WhiteNoiseAppState.reconnectAmberSetupSigner(
    runtime: MarmotInterface,
    account: String,
    requireMount: () -> Unit,
    requestPublicKey: (targetPackage: String?, expectedCertificatePin: String?) -> AmberPublicKeyResult,
): SetupSignerReconnectLease {
    val (savedPackage, savedCertPin) = withContext(Dispatchers.IO) { readVerifiedAmberPin(account) }
    val reported = withContext(Dispatchers.IO) { requestPublicKey(savedPackage, savedCertPin) }
    if (savedPackage != null && reported.signerPackage != savedPackage) {
        throw MarmotKitException.Runtime("signer package does not match pinned signer")
    }
    if (
        savedCertPin != null &&
        !withContext(Dispatchers.IO) {
            Nip55.verifyExpectedSignerCertificate(appContext, reported.signerPackage, savedCertPin)
        }
    ) {
        throw MarmotKitException.Runtime("could not verify the signer app")
    }
    return registerReconnectedAmberSigner(
        runtime = runtime,
        account = account,
        reportedPubkey = reported.pubkey,
        signerPackage = reported.signerPackage,
        savedPackage = savedPackage,
        savedCertPin = savedCertPin,
        requireMount = requireMount,
    )
}

private fun WhiteNoiseAppState.readVerifiedAmberPin(account: String): Pair<String?, String?> {
    val pkg = Nip55.savedSignerPackage(appContext, account)
    val pin = Nip55.savedSignerCertificate(appContext, account)
    if (pkg != null && !Nip55.isSignerPackageAvailable(appContext, pkg)) {
        throw MarmotKitException.ExternalSignerUnavailable(account)
    }
    if (pkg != null && pin != null && !Nip55.verifyExpectedSignerCertificate(appContext, pkg, pin)) {
        throw MarmotKitException.Runtime("could not verify the signer app")
    }
    return pkg to pin
}

@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.registerReconnectedAmberSigner(
    runtime: MarmotInterface,
    account: String,
    reportedPubkey: String,
    signerPackage: String,
    savedPackage: String?,
    savedCertPin: String?,
    requireMount: () -> Unit,
): SetupSignerReconnectLease =
    withAccountLifetime {
        requireMount()
        val canonical = withContext(Dispatchers.IO) { runtime.accountIdHex(reportedPubkey) }
        check(canonical == account) { "signer account does not match setup" }
        if (savedPackage != null && savedCertPin != null) {
            withContext(Dispatchers.IO) {
                runtime.registerExternalSigner(account, amberSigner.buildSigner(account))
            }
            SetupSignerReconnectLease.NoOp
        } else {
            val pendingBinding = amberSigner.createPendingBinding(signerPackage)
            if (pendingBinding.certificatePin == null) {
                pendingBinding.disarm()
                throw MarmotKitException.Runtime("could not verify the signer app")
            }
            var leaseDelivered = false
            try {
                withContext(Dispatchers.IO) {
                    runtime.registerExternalSigner(account, amberSigner.buildSigner(account, pendingBinding))
                }
                leaseDelivered = true
                amberReconnectLease(canonical, signerPackage, pendingBinding)
            } finally {
                if (!leaseDelivered) pendingBinding.disarm()
            }
        }
    }

private fun WhiteNoiseAppState.amberReconnectLease(
    canonicalAccount: String,
    signerPackage: String,
    pendingBinding: PendingSignerBinding,
): SetupSignerReconnectLease =
    object : SetupSignerReconnectLease {
        override fun commitIfVerified() {
            val existingPackage = Nip55.savedSignerPackage(appContext, canonicalAccount)
            val existingPin = Nip55.savedSignerCertificate(appContext, canonicalAccount)
            val matchesExistingPackage = existingPackage == null || existingPackage == signerPackage
            val matchesExistingPin =
                existingPin == null || Nip55.verifyExpectedSignerCertificate(appContext, signerPackage, existingPin)
            val matchesPendingPin =
                Nip55.verifyExpectedSignerCertificate(appContext, signerPackage, pendingBinding.certificatePin)
            val verified = pendingBinding.isActive() && pendingBinding.hasSignedEvent()
            val pinIntact = matchesExistingPackage && matchesExistingPin && matchesPendingPin
            if (verified && pinIntact && amberSigner.commitSignerBinding(canonicalAccount, signerPackage)) {
                pendingBinding.disarm()
            }
        }

        override fun disarm() {
            pendingBinding.disarm()
        }
    }

/**
 * Claims every external account MDK knows as a remote-signer account and returns their ids; none of them may get an
 * Amber callback. MDK's answer that an account has no NIP-46 credentials (`Unavailable`) leaves it an Amber account
 * unless it signed in with a remote signer here, whose pairing was then ended. Any other resume failure keeps the
 * remembered account unresolved, shown as unreachable with a retry.
 */
private suspend fun WhiteNoiseAppState.restoreRemoteSignerAccounts(accounts: List<AccountSummaryFfi>): Set<String> {
    val runtime = marmotOrNull() ?: return emptySet()
    remoteSigners.retainRuntime(runtime)
    val remembered = rememberedRemoteSignerAccounts()
    val claimed =
        coroutineScope {
            accounts
                .map { account ->
                    val knownRemote = account.accountIdHex in remembered
                    async {
                        // resumeRemoteSigner adopts or closes any native Nip46SessionFfi before returning,
                        // so cancelling sibling resumes never drops an unclosed session handle.
                        val outcome =
                            resumeRemoteSigner(runtime, account.label, account.accountIdHex, knownRemote)
                        when (outcome) {
                            // Disconnecting or signing out erases MDK's pairing; wait to be paired again.
                            RemoteSignerResume.Absent ->
                                if (knownRemote && marmotOrNull() === runtime) {
                                    remoteSigners.markWithoutSession(
                                        runtime,
                                        account.accountIdHex,
                                        RemoteSignerHealth.PairingEnded,
                                    )
                                    account.accountIdHex
                                } else {
                                    null
                                }
                            RemoteSignerResume.Restored -> {
                                rememberRemoteSignerAccount(account.accountIdHex, remote = true)
                                account.accountIdHex
                            }
                            is RemoteSignerResume.Unresolved -> {
                                val label = account.label.take(8)
                                val msg = outcome.error.readableMessage()
                                appStateDebug { "remote signer restore failed for $label: $msg" }
                                if (knownRemote) account.accountIdHex else null
                            }
                        }
                    }
                }.awaitAll()
                .filterNotNullTo(HashSet(accounts.size))
        }
    if (remoteSigners.hasSessions) watchRemoteSigners()
    return claimed
}

/** What resuming one account's MDK-owned NIP-46 session found. */
internal sealed interface RemoteSignerResume {
    data object Restored : RemoteSignerResume

    data object Absent : RemoteSignerResume

    class Unresolved(
        val error: Throwable,
    ) : RemoteSignerResume
}

/**
 * Resumes [accountRef]'s NIP-46 session on [runtime]. A cancellation as the IO context returns closes the session
 * here instead of dropping it unclosed (#3718); a delivered session belongs to the caller.
 */
@Suppress("MissingUseCall") // The caller owns the delivered session; openOwnedAcrossDispatch closes an undelivered one.
private suspend fun resumeOwnedRemoteSignerSession(
    runtime: MarmotInterface,
    accountRef: String,
): Nip46SessionFfi =
    openOwnedAcrossDispatch(close = Nip46SessionFfi::close) { deliver ->
        withContext(Dispatchers.IO) { deliver(runtime.nip46Resume(accountRef)) }
    }

/** Resumes [accountIdHex]'s session on [runtime] and records the outcome for display. */
internal suspend fun WhiteNoiseAppState.resumeRemoteSigner(
    runtime: MarmotInterface,
    accountRef: String,
    accountIdHex: String,
    showResumeFailure: Boolean = true,
): RemoteSignerResume =
    runCatchingCancellable { resumeOwnedRemoteSignerSession(runtime, accountRef) }.fold(
        onSuccess = { session ->
            // A runtime replaced while resume ran owns its own handles, so this stale session is closed, not recorded.
            if (marmotOrNull() === runtime) remoteSigners.adopt(runtime, accountIdHex, session) else session.close()
            RemoteSignerResume.Restored
        },
        onFailure = { error ->
            if (error is MarmotKitException.Nip46 && error.reason is Nip46ErrorFfi.Unavailable) {
                RemoteSignerResume.Absent
            } else {
                if (showResumeFailure && marmotOrNull() === runtime) {
                    remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.Unreachable)
                }
                RemoteSignerResume.Unresolved(error)
            }
        },
    )

/**
 * Creates or reopens the account behind a verified, Ready remote-signer session on [runtime], the runtime that
 * created it, then activates it like any imported identity. MDK persists the session's credentials; Android keeps
 * only the in-memory handle.
 */
internal suspend fun WhiteNoiseAppState.loginWithRemoteSigner(
    session: Nip46SessionFfi,
    runtime: MarmotInterface,
) {
    val epoch = runtimeGeneration
    val selection = accountSession.handoff.capture()
    val summary =
        withAccountLifetime {
            val current = marmot() === runtime && accountSession.handoff.isCurrent(selection)
            check(current) { "Remote signer owner was replaced" }
            withContext(Dispatchers.IO) {
                runtime.nip46Login(session, whiteNoiseNip65Relays, MarmotClient.bootstrapRelays, whiteNoiseInboxRelays)
            }
        }
    rememberRemoteSignerAccount(summary.accountIdHex, remote = true)
    // A runtime replaced while login ran owns its own handles; this session belongs to the old one.
    if (marmotOrNull() === runtime) remoteSigners.adopt(runtime, summary.accountIdHex, session)
    watchRemoteSigners()
    activateImportedIdentity(summary, runtime, epoch, selection)
}

/**
 * Attaches a freshly paired session from [runtime] to existing account [accountIdHex]. The previous pairing is
 * detached first, as MDK requires before a replacement; the account and its history stay. If attaching then fails,
 * the account shows that it needs pairing again instead of offering recovery on the detached session.
 */
internal suspend fun WhiteNoiseAppState.repairRemoteSigner(
    accountIdHex: String,
    session: Nip46SessionFfi,
    runtime: MarmotInterface,
) {
    val account = accounts.firstOrNull { it.accountIdHex == accountIdHex && it.externalSigning }
    checkNotNull(account) { "Remote signer account is gone" }
    withAccountLifetime {
        check(marmot() === runtime) { "Remote signer owner was replaced" }
        withContext(Dispatchers.IO) {
            // A failed removal leaves the old pairing attached, so nothing is marked and the error surfaces.
            runtime.nip46Remove(account.label)
            // The old handle is detached now; until registration commits the account needs pairing again.
            if (marmotOrNull() === runtime) {
                remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.PairingEnded)
            }
            runtime.nip46Register(account.label, session)
        }
    }
    rememberRemoteSignerAccount(accountIdHex, remote = true)
    if (marmotOrNull() === runtime) remoteSigners.adopt(runtime, accountIdHex, session)
    watchRemoteSigners()
}

/** MDK's account reference (its label) for [accountIdHex]; the hex itself when the account is not listed. */
internal fun WhiteNoiseAppState.accountRefFor(accountIdHex: String): String {
    val account = accounts.firstOrNull { it.accountIdHex == accountIdHex }
    return account?.label ?: accountIdHex
}

private const val REMOTE_SIGNER_ACCOUNTS_KEY = "remote_signer_accounts"

/**
 * Account ids that signed in with a remote signer on this device. MDK erases a pairing when it is disconnected or
 * the account signs out, so this non-secret list keeps such an account from being taken for an Amber account after
 * a restart.
 */
internal fun WhiteNoiseAppState.rememberedRemoteSignerAccounts(): Set<String> {
    val stored = preferences.getStringSet(REMOTE_SIGNER_ACCOUNTS_KEY, null)
    return stored.orEmpty()
}

/** Records whether [accountIdHex] signs with a remote signer; Amber sign-in clears the record durably. */
internal fun WhiteNoiseAppState.rememberRemoteSignerAccount(
    accountIdHex: String,
    remote: Boolean,
) = synchronized(remoteSigners) {
    val normalized = accountIdHex.trim().lowercase(java.util.Locale.ROOT)
    if (!remote) {
        remoteSigners.forget(accountIdHex)
        if (normalized != accountIdHex) remoteSigners.forget(normalized)
    }
    val current = rememberedRemoteSignerAccounts()
    val next =
        if (remote) {
            current + accountIdHex
        } else {
            current.filterNotTo(HashSet()) { it.trim().lowercase(java.util.Locale.ROOT) == normalized }
        }
    if (next != current) {
        val editor = preferences.edit()
        if (next.isEmpty()) {
            editor.remove(REMOTE_SIGNER_ACCOUNTS_KEY)
        } else {
            editor.putStringSet(REMOTE_SIGNER_ACCOUNTS_KEY, HashSet(next))
        }
        editor.commit()
    }
}

/**
 * Account residue reconciliation hook: durably removes remembered remote-signer account ids matching [match],
 * throwing on commit failure so reconciliation retries on the next accepted account list.
 */
internal fun WhiteNoiseAppState.removeRemoteSignerAccounts(match: AccountResidueMatch) {
    synchronized(remoteSigners) {
        val current = rememberedRemoteSignerAccounts()
        val removed = current.filter(match::accountId)
        if (removed.isEmpty()) return
        removed.forEach(remoteSigners::forget)
        val remaining = current - removed.toSet()
        val editor = preferences.edit()
        if (remaining.isEmpty()) {
            editor.remove(REMOTE_SIGNER_ACCOUNTS_KEY)
        } else {
            editor.putStringSet(REMOTE_SIGNER_ACCOUNTS_KEY, HashSet(remaining))
        }
        check(editor.commit()) { "remote signer account cleanup not saved" }
    }
}
