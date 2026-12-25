package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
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
import java.util.Locale

internal const val ATTACHMENT_POLICY_ENFORCED_KEY_PREFIX = "attachment_policy_enforced:"
internal const val ATTACHMENT_POLICY_ENFORCEMENT_VERSION = 1

/** Shared-preference key storing [label]'s persisted attachment-policy enforcement marker. */
internal fun attachmentPolicyEnforcedKey(label: String): String {
    val trimmed = label.trim()
    return "$ATTACHMENT_POLICY_ENFORCED_KEY_PREFIX$trimmed:state"
}

/** Versioned value binding a persisted attachment-policy marker to [accountIdHex]. */
internal fun attachmentPolicyEnforcedValue(
    accountIdHex: String,
    version: Int = ATTACHMENT_POLICY_ENFORCEMENT_VERSION,
): String = "$version:${accountIdHex.trim().lowercase(Locale.ROOT)}"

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
 * Accounts confirmed at automatic acquisition, both in-memory for the active runtime and optionally
 * persisted across process restarts in [SharedPreferences] keyed by trimmed label and bound to
 * `(policyVersion, accountIdHex)`. Android is the only writer of this policy and `allowBackup="false"`,
 * so confirmed signed-in accounts skip repeat cold-start native reads while version bumps, removed/recreated
 * accounts, sign-out restores, and identity creation/import paths always re-verify natively.
 */
internal class EnforcedAttachmentPolicyAccounts(
    private val preferencesProvider: () -> SharedPreferences? = { null },
) {
    private var owner = WeakReference<Any>(null)
    private val accounts = mutableMapOf<String, String>()
    private var generation = 0L

    /** The accounts of the complete list [accountRefs] that [runtime] has not confirmed yet. */
    @Synchronized
    fun pending(
        runtime: Any,
        accountRefs: List<String>,
    ): List<String> {
        resetIfNewRuntime(runtime)
        accounts.keys.retainAll(accountRefs.toSet())
        return accountRefs.filterNot(accounts::containsKey)
    }

    /**
     * Signed-in accounts in the complete local inventory [localAccounts] that still need native
     * attachment-policy verification. Signed-out accounts are evicted from both in-memory and
     * persisted caches so restoring them always re-verifies natively.
     *
     * [onGeneration] receives the tracker epoch captured for this batch so [confirmAccount] can
     * reject stale completions after a runtime replacement, sign-out, or concurrent [forget].
     */
    @Synchronized
    fun pendingSignedIn(
        runtime: Any,
        localAccounts: List<AccountSummaryFfi>,
        onGeneration: (Long) -> Unit = {},
    ): List<AccountSummaryFfi> {
        resetIfNewRuntime(runtime)
        val signedIn = localAccounts.filterNot { it.signedOut }
        val signedInLabels = signedIn.mapTo(hashSetOf()) { it.label }
        if (accounts.keys.retainAll(signedInLabels)) generation++
        val prefs = preferencesProvider()
        if (prefs != null && pruneStalePersistedMarkers(prefs, signedIn)) generation++
        val pending =
            signedIn.filter { account ->
                val expected = attachmentPolicyEnforcedValue(account.accountIdHex)
                if (accounts[account.label] == expected) return@filter false
                if (prefs != null && prefs.getString(attachmentPolicyEnforcedKey(account.label), null) == expected) {
                    accounts[account.label] = expected
                    false
                } else {
                    if (accounts.remove(account.label) != null) generation++
                    true
                }
            }
        onGeneration(generation)
        return pending
    }

    /** Records that [runtime] holds [accountRef] at automatic acquisition. */
    @Synchronized
    fun confirm(
        runtime: Any,
        accountRef: String,
    ) {
        if (owner.get() === runtime) accounts[accountRef] = ""
    }

    /**
     * Records in-memory and persisted confirmation after [account] is enforced, ignoring completions
     * from a superseded [runtime] or stale [expectedGeneration].
     */
    @Synchronized
    fun confirmAccount(
        runtime: Any,
        account: AccountSummaryFfi,
        expectedGeneration: Long? = null,
    ) {
        if (owner.get() !== runtime || (expectedGeneration != null && generation != expectedGeneration)) return
        val value = attachmentPolicyEnforcedValue(account.accountIdHex)
        accounts[account.label] = value
        val prefs = preferencesProvider() ?: return
        val key = attachmentPolicyEnforcedKey(account.label)
        if (prefs.getString(key, null) != value) {
            prefs.edit().putString(key, value).apply()
        }
    }

    /**
     * Drops cached confirmation for [accountRefs] and invalidates in-flight confirmations. When
     * [removePersisted] is false, leaves disk removal to a caller that commits preference cleanup
     * synchronously off Main (such as Sign Out & Wipe).
     */
    @Synchronized
    fun forget(
        accountRefs: Iterable<String>,
        removePersisted: Boolean = true,
    ) {
        val prefs = if (removePersisted) preferencesProvider() else null
        val keysToRemove = mutableListOf<String>()
        var anyRef = false
        for (ref in accountRefs) {
            anyRef = true
            accounts.remove(ref)
            if (prefs != null) {
                val key = attachmentPolicyEnforcedKey(ref)
                if (prefs.contains(key)) keysToRemove += key
            }
        }
        if (anyRef) generation++
        if (prefs != null && keysToRemove.isNotEmpty()) {
            val editor = prefs.edit()
            keysToRemove.forEach(editor::remove)
            editor.apply()
        }
    }

    /** Clears the in-memory runtime set and advances the epoch whenever [runtime] changes. */
    private fun resetIfNewRuntime(runtime: Any) {
        if (owner.get() !== runtime) {
            owner = WeakReference(runtime)
            accounts.clear()
            generation++
        }
    }

    /**
     * Removes persisted markers for accounts that signed out, departed, or changed version/identity.
     * Returns true when at least one stale marker was pruned.
     */
    private fun pruneStalePersistedMarkers(
        prefs: SharedPreferences,
        signedInAccounts: List<AccountSummaryFfi>,
    ): Boolean {
        val liveExpected =
            signedInAccounts.associate {
                attachmentPolicyEnforcedKey(it.label) to attachmentPolicyEnforcedValue(it.accountIdHex)
            }
        val staleKeys =
            prefs.all.entries.mapNotNull { (key, value) ->
                if (!key.startsWith(ATTACHMENT_POLICY_ENFORCED_KEY_PREFIX)) return@mapNotNull null
                val expected = liveExpected[key]
                if (expected == null || value != expected) key else null
            }
        if (staleKeys.isNotEmpty()) {
            val editor = prefs.edit()
            staleKeys.forEach(editor::remove)
            editor.apply()
        }
        return staleKeys.isNotEmpty()
    }

    companion object {
        /** Binds the app's main preferences store lazily for persisted attachment-policy markers. */
        fun attachPreferences(provider: () -> SharedPreferences?) {
            enforcedAttachmentPolicyPreferences = provider
        }

        /** Evicts attachment-policy confirmation for [accountRef] and invalidates in-flight confirmations. */
        fun forgetAccount(
            accountRef: String,
            removePersisted: Boolean = true,
        ) {
            enforcedAttachmentPolicyAccounts.forget(listOf(accountRef), removePersisted = removePersisted)
        }
    }
}

@Volatile private var enforcedAttachmentPolicyPreferences: () -> SharedPreferences? = { null }

private val enforcedAttachmentPolicyAccounts =
    EnforcedAttachmentPolicyAccounts { enforcedAttachmentPolicyPreferences() }

/** Enforces the policy for signed-in accounts in [accounts], skipping confirmed accounts. */
private suspend fun MarmotInterface.enforceAppOwnedAttachmentPolicyForAccounts(accounts: List<AccountSummaryFfi>) {
    var capturedGeneration = 0L
    val pending = enforcedAttachmentPolicyAccounts.pendingSignedIn(this, accounts) { capturedGeneration = it }
    if (pending.isEmpty()) return
    val byLabel = pending.associateBy(AccountSummaryFfi::label)
    enforceAppOwnedAttachmentAcquisitionPolicy(
        accountRefs = pending.map(AccountSummaryFfi::label),
        readPolicy = { accountRef -> attachmentDownloadPolicy(accountRef) },
        writePolicy = { accountRef, policy -> setAttachmentDownloadPolicy(accountRef, policy) },
        onEnforced = { accountRef ->
            byLabel[accountRef]?.let {
                enforcedAttachmentPolicyAccounts.confirmAccount(this, it, capturedGeneration)
            }
        },
    )
}

/** Enables host-managed native demand without changing native numeric limits. */
internal suspend fun MarmotInterface.enforceAppOwnedAttachmentAcquisitionPolicy(accountRefs: Iterable<String>) {
    val refs = accountRefs.toList()
    enforcedAttachmentPolicyAccounts.forget(refs)
    enforceAppOwnedAttachmentAcquisitionPolicy(
        accountRefs = refs,
        readPolicy = { accountRef -> attachmentDownloadPolicy(accountRef) },
        writePolicy = { accountRef, policy -> setAttachmentDownloadPolicy(accountRef, policy) },
    )
}

/** Apply policy before start and return only signed-in accounts eligible for notification migration. */
internal suspend fun MarmotInterface.enforceAppOwnedAttachmentAcquisitionForKnownAccounts(): List<AccountSummaryFfi> =
    listAccountsWithAppAttachmentPolicy().filterNot { it.signedOut }

/** Returns all local accounts after enabling host-managed demand for newly discovered signed-in identities. */
internal suspend fun MarmotInterface.listAccountsWithAppAttachmentPolicy(): List<AccountSummaryFfi> {
    val accounts = listAccounts()
    enforceAppOwnedAttachmentPolicyForAccounts(accounts)
    return accounts
}

/**
 * Creates an identity and returns its durable native receipt. Its NIP-65 list declares [whiteNoiseNip65Relays] and
 * its Inbox list [whiteNoiseInboxRelays], while publication uses the full bootstrap relay set. [selectedRelaysOnly]
 * keeps the account off public indexers, and MDK saves that choice with the account.
 */
internal suspend fun MarmotInterface.createIdentityWithBootstrapRelays(selectedRelaysOnly: Boolean = false) =
    createIdentity(whiteNoiseNip65Relays, MarmotClient.bootstrapRelays, whiteNoiseInboxRelays, selectedRelaysOnly)

/**
 * Creates an identity on the same relays whose first public kind-0 is [profile], so contacts never see the
 * key-derived default name before the chosen one (mdk#2216). Unlike [createIdentityWithBootstrapRelays] it
 * returns at local readiness, so the caller retains the receipt before [awaitAccountNetworkReady].
 * [selectedRelaysOnly] keeps the account off public indexers, and MDK saves that choice with the account.
 */
internal suspend fun MarmotInterface.createNamedIdentity(
    profile: UserProfileMetadataFfi,
    selectedRelaysOnly: Boolean = false,
): IdentityCreationResultFfi {
    val relays = MarmotClient.bootstrapRelays
    return createIdentityWithInitialProfile(
        profile,
        whiteNoiseNip65Relays,
        relays,
        whiteNoiseInboxRelays,
        selectedRelaysOnly,
    )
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

internal val RESUMABLE_SETUP = setOf(AccountSetupReadinessFfi.LOCAL_READY, AccountSetupReadinessFfi.PUBLISHING)
internal const val ACCOUNT_NETWORK_READY_TIMEOUT_MILLIS = 60_000L

// Include the original 250 ms boundary so later polls don't drift past it.
private val INITIAL_ACCOUNT_NETWORK_READY_DELAYS_MILLIS = listOf(50L, 100L, 100L)
private const val STEADY_POLL_MILLIS = 250L
