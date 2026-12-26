@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfi
import dev.ipf.whitenoise.android.amber.AmberPublicKeyResult
import dev.ipf.whitenoise.android.amber.AmberReconnectChallenge
import dev.ipf.whitenoise.android.amber.Nip55
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.core.nostr.NostrEventVerifier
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
 * get an Amber callback, because registering one would replace the restored remote signer. When stored chats open
 * beside native start, every external account is a known Amber one, and nothing here waits for that start: only
 * until MDK has taken each callback.
 */
internal suspend fun WhiteNoiseAppState.reregisterExternalSigners() {
    val externalAccounts = accounts.filter { it.externalSigning && !it.unlinked }
    if (externalAccounts.isEmpty()) {
        marmotOrNull()?.let(remoteSigners::retainRuntime)
        migrateLegacyAmberBindingsSafely(emptyList())
        return
    }
    if (nativeStart.openedStoredChats) {
        marmotOrNull()?.let(remoteSigners::retainRuntime)
        registerAmberSignersBesideNativeStart(externalAccounts)
        return
    }
    val remote = restoreRemoteSignerAccounts(externalAccounts)
    registerAmberSigners(externalAccounts.filter { it.accountIdHex !in remote })
}

/**
 * Whether every account's signer is positively known before native start: it signs here, or this device saved Amber
 * for that account. The device-wide Amber preference of older installs identifies no account, and an account that
 * cannot sign may still have a remote pairing only MDK knows, so both wait for start.
 */
internal suspend fun WhiteNoiseAppState.signsWithoutNativeStart(stored: List<AccountSummaryFfi>): Boolean =
    withContext(Dispatchers.IO) {
        stored.filterNot { it.unlinked }.all {
            if (it.externalSigning) {
                !isRememberedRemoteSignerAccount(it.accountIdHex) &&
                    Nip55.hasOwnSignerBinding(appContext, it.accountIdHex) &&
                    Nip55.savedSignerPackage(appContext, it.accountIdHex) in AMBER_PACKAGES
            } else {
                it.localSigning
            }
        }
    }

private val AMBER_PACKAGES = setOf(Nip55.AMBER_PACKAGE, Nip55.AMBER_DEBUG_PACKAGE)

/**
 * Hands MDK the callback of every Amber account. One that fails is logged and does not stop the others. [onTaken]
 * gets each account ID once MDK has taken its callback, or once its registration ended without that.
 */
internal suspend fun WhiteNoiseAppState.registerAmberSigners(
    amberAccounts: List<AccountSummaryFfi>,
    onTaken: (accountIdHex: String) -> Unit = {},
) {
    migrateLegacyAmberBindingsSafely(amberAccounts.map(AccountSummaryFfi::accountIdHex))
    if (amberAccounts.isEmpty()) return
    coroutineScope {
        amberAccounts
            .map { account ->
                async {
                    val taken = { onTaken(account.accountIdHex) }
                    val signer = KeyReadReportingSigner(amberSigner.buildSigner(account.accountIdHex), taken)
                    runCatchingCancellable {
                        marmotIo { registerExternalSigner(account.label, signer) }
                    }.onFailure {
                        val label = account.label.take(8)
                        appStateDebug(it) { "external signer re-register failed for $label: ${it.readableMessage()}" }
                    }
                    taken()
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

/**
 * Reattaches the signer an interrupted external setup needs. A remote-signer account reconnects its MDK session;
 * any other external account targets its existing verified signer binding directly, or verifies a fresh signed
 * reconnect challenge and persists the package and certificate pin before retrying onboarding (#5126).
 */
@Suppress("LongParameterList")
internal suspend fun WhiteNoiseAppState.reconnectSetupSigner(
    runtime: MarmotInterface,
    account: String,
    isMountCurrent: () -> Boolean,
    pendingAmberReconnect: PendingAmberReconnectSelection = PendingAmberReconnectSelection(),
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
    verifyChallengeEvent: (NostrEvent) -> Boolean = NostrEventVerifier::verifies,
) {
    /** Cancels reconnect once this setup mount or its owning runtime has been replaced. */
    fun requireMount() {
        if (!isMountCurrent() || marmotOrNull() !== runtime) throw CancellationException("Setup mount was replaced")
    }
    requireMount()
    val rememberedRemote = withContext(Dispatchers.IO) { isRememberedRemoteSignerAccount(account) }
    val needsRemoteResume =
        remoteSigners.session(runtime, account) == null &&
            (remoteSigners.status(account) != null || rememberedRemote)
    if (needsRemoteResume) {
        resumeRemoteSigner(runtime, accountRefFor(account), account)
    }
    requireMount()
    val session = remoteSigners.session(runtime, account)
    // An unresolved remote-signer account never falls back to Amber, which would replace its signer.
    check(session != null || (remoteSigners.status(account) == null && !rememberedRemote)) {
        "Remote signer session is unavailable"
    }
    if (session != null) {
        withAccountLifetime {
            requireMount()
            withContext(Dispatchers.IO) {
                try {
                    session.connect()
                } finally {
                    remoteSigners.refresh()
                }
            }
        }
        if (marmotOrNull() === runtime) watchRemoteSigners()
    } else {
        reconnectAmberSetupSigner(
            runtime = runtime,
            account = account,
            requireMount = ::requireMount,
            pendingAmberReconnect = pendingAmberReconnect,
            requestPublicKey = requestPublicKey,
            verifyChallengeEvent = verifyChallengeEvent,
        )
    }
}

@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.reconnectAmberSetupSigner(
    runtime: MarmotInterface,
    account: String,
    requireMount: () -> Unit,
    pendingAmberReconnect: PendingAmberReconnectSelection,
    requestPublicKey: (targetPackage: String?, expectedCertificatePin: String?) -> AmberPublicKeyResult,
    verifyChallengeEvent: (NostrEvent) -> Boolean,
) {
    val (savedPackage, savedCertPin) = withContext(Dispatchers.IO) { readVerifiedAmberPin(account) }
    val unpinned = savedPackage == null || savedCertPin == null
    val rememberedPackage =
        if (unpinned) {
            withContext(Dispatchers.IO) {
                pendingAmberReconnect.matching(account) { pkg, pin ->
                    Nip55.isSignerPackageAvailable(appContext, pkg) &&
                        Nip55.verifyExpectedSignerCertificate(appContext, pkg, pin)
                }
            }
        } else {
            pendingAmberReconnect.clear()
            null
        }
    val signerPackage =
        rememberedPackage
            ?: resolveReconnectAmberPackage(
                runtime = runtime,
                account = account,
                savedPackage = savedPackage,
                savedCertPin = savedCertPin,
                requireMount = requireMount,
                requestPublicKey = requestPublicKey,
            )
    if (unpinned) {
        verifyAndCommitUnpinnedAmberBinding(
            canonical = account,
            signerPackage = signerPackage,
            requireMount = requireMount,
            pendingAmberReconnect = pendingAmberReconnect,
            verifyChallengeEvent = verifyChallengeEvent,
        )
    }
    withAccountLifetime {
        requireMount()
        withContext(Dispatchers.IO) {
            runtime.registerExternalSigner(account, amberSigner.buildSigner(account))
        }
    }
}

@Suppress("LongParameterList")
private suspend fun WhiteNoiseAppState.resolveReconnectAmberPackage(
    runtime: MarmotInterface,
    account: String,
    savedPackage: String?,
    savedCertPin: String?,
    requireMount: () -> Unit,
    requestPublicKey: (targetPackage: String?, expectedCertificatePin: String?) -> AmberPublicKeyResult,
): String {
    val reported = withContext(Dispatchers.IO) { requestPublicKey(savedPackage, savedCertPin) }
    if (savedPackage != null && reported.signerPackage != savedPackage) {
        throw MarmotKitException.Runtime("signer package does not match pinned signer")
    }
    val certMismatch =
        savedCertPin != null &&
            !withContext(Dispatchers.IO) {
                Nip55.verifyExpectedSignerCertificate(appContext, reported.signerPackage, savedCertPin)
            }
    if (certMismatch) {
        throw MarmotKitException.Runtime("could not verify the signer app")
    }
    val canonical =
        withAccountLifetime {
            requireMount()
            withContext(Dispatchers.IO) { runtime.accountIdHex(reported.pubkey) }
        }
    check(canonical == account) { "signer account does not match setup" }
    return reported.signerPackage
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

/**
 * Proves private-key possession over a fresh kind-450 challenge before persisting an unpinned Amber signer's
 * package and certificate pin. Runs outside native account lifetime so interactive signer UI never blocks shutdown.
 */
@Suppress("ThrowsCount")
private suspend fun WhiteNoiseAppState.verifyAndCommitUnpinnedAmberBinding(
    canonical: String,
    signerPackage: String,
    requireMount: () -> Unit,
    pendingAmberReconnect: PendingAmberReconnectSelection,
    verifyChallengeEvent: (NostrEvent) -> Boolean,
) {
    val pendingBinding = withContext(Dispatchers.IO) { amberSigner.createPendingBinding(signerPackage) }
    val certificatePin = pendingBinding.certificatePin
    if (certificatePin == null) {
        pendingAmberReconnect.clear()
        pendingBinding.disarm()
        throw MarmotKitException.Runtime("could not verify the signer app")
    }
    // Keep the unverified selection only in memory for this setup mount so unlocking after App Lock = Immediately
    // can resume directly at proof-of-possession signing without persisting a pin before verification (#5126).
    pendingAmberReconnect.remember(canonical, signerPackage, certificatePin)
    try {
        val challenge = AmberReconnectChallenge.create(canonical)
        val signedEventJson =
            try {
                withContext(Dispatchers.IO) {
                    amberSigner.buildSigner(canonical, pendingBinding).signEvent(challenge.toUnsignedEventJson())
                }
            } catch (failure: MarmotKitException) {
                if (failure is MarmotKitException.ExternalSignerRejected ||
                    failure is MarmotKitException.ExternalSignerUnanswered
                ) {
                    pendingAmberReconnect.clear()
                }
                throw failure
            }
        val verified =
            withContext(Dispatchers.IO) {
                challenge.verifySignedEvent(signedEventJson, verifyChallengeEvent)
            }
        if (!verified) {
            pendingAmberReconnect.clear()
            throw MarmotKitException.Runtime("could not verify signer proof of possession")
        }
        requireMount()
        withContext(Dispatchers.IO) {
            commitVerifiedAmberPin(canonical, signerPackage, certificatePin)
        }
        pendingAmberReconnect.clear()
    } finally {
        pendingBinding.disarm()
    }
}

private fun WhiteNoiseAppState.commitVerifiedAmberPin(
    canonical: String,
    signerPackage: String,
    expectedPin: String,
) {
    val existingPackage = Nip55.savedSignerPackage(appContext, canonical)
    val existingPin = Nip55.savedSignerCertificate(appContext, canonical)
    if (existingPackage != null && existingPackage != signerPackage) {
        throw MarmotKitException.Runtime("signer package does not match pinned signer")
    }
    val pinMatches =
        Nip55.verifyExpectedSignerCertificate(appContext, signerPackage, expectedPin) &&
            (existingPin == null || Nip55.verifyExpectedSignerCertificate(appContext, signerPackage, existingPin))
    if (!pinMatches || !amberSigner.commitSignerBinding(canonical, signerPackage)) {
        throw MarmotKitException.Runtime("could not verify the signer app")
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
            if (marmotOrNull() === runtime) {
                remoteSigners.adopt(runtime, accountIdHex, session)
            } else {
                session.close()
            }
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
    if (marmotOrNull() === runtime) {
        remoteSigners.adopt(runtime, accountIdHex, session)
    }
    watchRemoteSigners()
}

/** MDK's account reference (its label) for [accountIdHex]; the hex itself when the account is not listed. */
internal fun WhiteNoiseAppState.accountRefFor(accountIdHex: String): String =
    accounts.firstOrNull { it.accountIdHex == accountIdHex }?.label
        ?: accountIdHex

private const val REMOTE_SIGNER_ACCOUNTS_KEY = "remote_signer_accounts"

/**
 * Account ids that signed in with a remote signer on this device. MDK erases a pairing when it is disconnected or
 * the account signs out, so this non-secret list keeps such an account from being taken for an Amber account after
 * a restart.
 */
internal fun WhiteNoiseAppState.rememberedRemoteSignerAccounts(): Set<String> =
    preferences
        .getStringSet(REMOTE_SIGNER_ACCOUNTS_KEY, null)
        .orEmpty()

/** Whether [accountIdHex] is recorded as a remote-signer account on this device (case-insensitive). */
internal fun WhiteNoiseAppState.isRememberedRemoteSignerAccount(accountIdHex: String): Boolean {
    val normalized = accountIdHex.trim().lowercase(java.util.Locale.ROOT)
    return rememberedRemoteSignerAccounts().any {
        it.trim().lowercase(java.util.Locale.ROOT) == normalized
    }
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

/**
 * In-memory signer selection held for one mounted setup session so returning from Amber's public-key prompt
 * under App Lock = Immediately lets the user unlock and resume directly at proof-of-possession signing (#5126).
 * Never persisted until the challenge signature verifies.
 */
internal class PendingAmberReconnectSelection {
    @Volatile
    private var selected: Selected? = null

    private data class Selected(
        val account: String,
        val signerPackage: String,
        val certificatePin: String,
    )

    /** Remembers the signer package and certificate pin chosen for [account]. */
    fun remember(
        account: String,
        signerPackage: String,
        certificatePin: String,
    ) {
        selected = Selected(account, signerPackage, certificatePin)
    }

    /** The remembered signer for [account] while its certificate verifies; forgets it when the check fails. */
    fun matching(
        account: String,
        verifyCertificate: (signerPackage: String, expectedPin: String) -> Boolean,
    ): String? {
        val current = selected?.takeIf { it.account == account } ?: return null
        return if (verifyCertificate(current.signerPackage, current.certificatePin)) {
            current.signerPackage
        } else {
            selected = null
            null
        }
    }

    /** Forgets the remembered signer. */
    fun clear() {
        selected = null
    }
}
