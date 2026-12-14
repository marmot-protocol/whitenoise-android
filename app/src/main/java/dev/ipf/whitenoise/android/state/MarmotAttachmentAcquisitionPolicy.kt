package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * Enables the native worker in a HOST_MANAGED runtime, which starts denied and never discovers attachments
 * automatically. Android supplies demand and per-account network permissions; Marmot owns bytes and retries.
 * Migrates the 0.10.3 containment flag without changing retention, reserve, or transfer limits.
 */
internal suspend fun enforceAppOwnedAttachmentAcquisitionPolicy(
    accountRefs: Iterable<String>,
    readPolicy: suspend (String) -> AttachmentDownloadPolicyFfi,
    writePolicy: suspend (String, AttachmentDownloadPolicyFfi) -> Unit,
    onEnforced: (String) -> Unit = {},
) {
    accountRefs.distinct().forEach { accountRef ->
        val current = readPolicy(accountRef)
        if (!current.automatic) writePolicy(accountRef, current.copy(automatic = true))
        onEnforced(accountRef)
    }
}

/**
 * Accounts one runtime has already confirmed at automatic acquisition. Android is the only writer of this policy,
 * so a confirmed account stays enforced while that runtime lives, and each native policy read (one account store
 * query, hundreds of milliseconds on a cold start) runs once per account instead of on every account refresh.
 * Only full account lists use it: an account missing from one is forgotten, so a re-created account is read again.
 * Identity creation paths always read, since they may reuse the label of a removed account.
 */
internal class EnforcedAttachmentPolicyAccounts {
    private var owner = WeakReference<Any>(null)
    private val accounts = mutableSetOf<String>()

    /** The accounts of the complete list [accountRefs] that [runtime] has not confirmed yet. */
    @Synchronized
    fun pending(
        runtime: Any,
        accountRefs: List<String>,
    ): List<String> {
        if (owner.get() !== runtime) {
            owner = WeakReference(runtime)
            accounts.clear()
        }
        accounts.retainAll(accountRefs.toSet())
        return accountRefs.filterNot(accounts::contains)
    }

    /** Records that [runtime] holds [accountRef] at automatic acquisition. */
    @Synchronized
    fun confirm(
        runtime: Any,
        accountRef: String,
    ) {
        if (owner.get() === runtime) accounts += accountRef
    }
}

private val enforcedAttachmentPolicyAccounts = EnforcedAttachmentPolicyAccounts()

/** Enforces the policy for the complete account list [accountRefs], skipping accounts this runtime confirmed. */
private suspend fun MarmotInterface.enforceAppOwnedAttachmentAcquisitionForAccountList(accountRefs: List<String>) {
    enforceAppOwnedAttachmentAcquisitionPolicy(
        accountRefs = enforcedAttachmentPolicyAccounts.pending(this, accountRefs),
        readPolicy = { accountRef -> attachmentDownloadPolicy(accountRef) },
        writePolicy = { accountRef, policy -> setAttachmentDownloadPolicy(accountRef, policy) },
        onEnforced = { accountRef -> enforcedAttachmentPolicyAccounts.confirm(this, accountRef) },
    )
}

/** Enables host-managed native demand without changing native numeric limits. */
internal suspend fun MarmotInterface.enforceAppOwnedAttachmentAcquisitionPolicy(accountRefs: Iterable<String>) {
    enforceAppOwnedAttachmentAcquisitionPolicy(
        accountRefs = accountRefs,
        readPolicy = { accountRef -> attachmentDownloadPolicy(accountRef) },
        writePolicy = { accountRef, policy -> setAttachmentDownloadPolicy(accountRef, policy) },
    )
}

/** Apply policy before start and return only signed-in accounts eligible for notification migration. */
internal suspend fun MarmotInterface.enforceAppOwnedAttachmentAcquisitionForKnownAccounts(): List<AccountSummaryFfi> =
    listAccountsWithAppAttachmentPolicy().filterNot { it.signedOut }

/** Returns accounts after enabling host-managed demand for newly discovered identities. */
internal suspend fun MarmotInterface.listAccountsWithAppAttachmentPolicy(): List<AccountSummaryFfi> {
    val accounts = listAccounts()
    enforceAppOwnedAttachmentAcquisitionForAccountList(accounts.map(AccountSummaryFfi::label))
    return accounts
}

/**
 * Creates an identity and returns its durable native receipt. Its NIP-65 list declares [whiteNoiseNip65Relays] and
 * its Inbox list [whiteNoiseInboxRelays], while publication uses the full bootstrap relay set.
 */
internal suspend fun MarmotInterface.createIdentityWithBootstrapRelays(): AccountSummaryFfi {
    val relays = MarmotClient.bootstrapRelays
    return createIdentity(whiteNoiseNip65Relays, relays, whiteNoiseInboxRelays)
}

/**
 * Creates an identity on the same relays whose first public kind-0 is [profile], so contacts never see the
 * key-derived default name before the chosen one (mdk#2216). Unlike [createIdentityWithBootstrapRelays] it
 * returns at local readiness, so the caller retains the receipt before [awaitAccountNetworkReady].
 */
internal suspend fun MarmotInterface.createNamedIdentity(profile: UserProfileMetadataFfi): IdentityCreationResultFfi {
    val relays = MarmotClient.bootstrapRelays
    return createIdentityWithInitialProfile(profile, whiteNoiseNip65Relays, relays, whiteNoiseInboxRelays)
}

/**
 * Polls native setup readiness until relay lists and the initial KeyPackage are published, while MDK's
 * background setup continues. Recovery and an expired wait surface as MDK's own typed setup errors.
 *
 * MDK stops background setup after a few quick attempts and resumes it only from `start()`. A retry passes
 * [resume], which runs once, before the timed wait, when the first read still shows local or publishing setup.
 * Android never calls creation again to resume, because racing a just-finished setup would create a second
 * account. MDK's own resume re-checks the setup journal and has the same narrow race on its side.
 */
internal suspend fun awaitAccountNetworkReady(
    accountRef: String,
    timeoutMillis: Long = ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS,
    resume: (suspend () -> Unit)? = null,
    readiness: suspend (String) -> AccountSetupReadinessFfi,
) {
    if (resume != null && readiness(accountRef) in RESUMABLE_SETUP) resume()
    withTimeoutOrNull(timeoutMillis) {
        val initialDelays = INITIAL_ACCOUNT_NETWORK_READY_DELAYS_MILLIS.iterator()
        while (true) {
            when (readiness(accountRef)) {
                AccountSetupReadinessFfi.NETWORK_READY -> return@withTimeoutOrNull
                AccountSetupReadinessFfi.RECOVERY_REQUIRED -> throw MarmotKitException.AccountSetupRecoveryRequired()
                else -> {
                    val pollMillis = if (initialDelays.hasNext()) initialDelays.next() else STEADY_POLL_MILLIS
                    delay(pollMillis)
                }
            }
        }
    } ?: throw MarmotKitException.AccountSetupRetryRequired()
}

private val RESUMABLE_SETUP = setOf(AccountSetupReadinessFfi.LOCAL_READY, AccountSetupReadinessFfi.PUBLISHING)
internal const val ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS = 60_000L

// Include the original 250 ms boundary so later polls don't drift past it.
private val INITIAL_ACCOUNT_NETWORK_READY_DELAYS_MILLIS = listOf(50L, 100L, 100L)
private const val STEADY_POLL_MILLIS = 250L
