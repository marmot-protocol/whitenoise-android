package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private val TRUSTED_SENDER_HEX_PATTERN = Regex("^[0-9a-fA-F]{64}$")

/** Normalizes a canonical 64-character hex public key, or returns null for invalid input. */
internal fun normalizeTrustedSenderHex(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    return if (TRUSTED_SENDER_HEX_PATTERN.matches(trimmed)) trimmed.lowercase(Locale.ROOT) else null
}

/** Load lifecycle for the active account's native automatic-fetch trust state. */
internal enum class TrustedFetchLoadStatus {
    Loading,
    Ready,
    Failed,
}

/**
 * Transient, account-scoped view of MDK's authoritative automatic-fetch sender audience and trusted-sender list.
 * Distinguishes loading and read failure from a genuinely empty trusted-people list.
 */
@Immutable
internal data class TrustedFetchPolicySnapshot(
    val accountRef: String? = null,
    val runtimeGeneration: Int = -1,
    val status: TrustedFetchLoadStatus = TrustedFetchLoadStatus.Loading,
    val senderAudience: AutoFetchSenderAudienceFfi = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
    val trustedSenders: Set<String> = emptySet(),
    val savingAudience: Boolean = false,
    val busySenders: Set<String> = emptySet(),
    val clearingAll: Boolean = false,
) {
    /** True when the loaded account restricts automatic attachment downloads to explicitly trusted senders. */
    val isRestricted: Boolean
        get() = status == TrustedFetchLoadStatus.Ready && senderAudience == AutoFetchSenderAudienceFfi.TRUSTED_ONLY

    /** True when [pubkeyHex] is in the loaded trusted-sender allowlist. */
    fun isSenderTrusted(pubkeyHex: String?): Boolean {
        val normalized = normalizeTrustedSenderHex(pubkeyHex) ?: return false
        return normalized in trustedSenders
    }

    /** True when [pubkeyHex] belongs to an in-flight add/remove or clear-all mutation. */
    fun isSenderBusy(pubkeyHex: String?): Boolean {
        val normalized = normalizeTrustedSenderHex(pubkeyHex)
        return clearingAll || (normalized != null && normalized in busySenders)
    }
}

/** Pair returned by one authoritative MDK read of an account's fetch policy and trusted senders. */
internal data class TrustedFetchNativeState(
    val policy: AutomaticFetchPolicyFfi,
    val trustedSenders: List<String>,
)

/**
 * Account-scoped mirror of MDK's durable automatic-fetch audience and trusted-sender list.
 * MDK remains the sole persistent owner; this mirror only holds transient view state and rejects late
 * responses after an account switch or runtime replacement.
 */
internal class TrustedFetchPolicyMirror {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loadGeneration = AtomicLong()
    private val bindingGeneration = AtomicLong()
    private var loadJob: Job? = null

    @Volatile
    private var atomicSnapshot = TrustedFetchPolicySnapshot()
    private var composeSnapshot by mutableStateOf(TrustedFetchPolicySnapshot())

    /** Compose-observable snapshot for UI surfaces. */
    val snapshot: TrustedFetchPolicySnapshot get() = composeSnapshot

    /** Atomic snapshot for off-main reads. */
    val currentSnapshot: TrustedFetchPolicySnapshot get() = atomicSnapshot

    /** Binds to [accountRef] and [runtimeGeneration], resetting stale account state and reading MDK. */
    fun bind(
        accountRef: String?,
        runtimeGeneration: Int,
        load: suspend (String) -> TrustedFetchNativeState,
    ) {
        val current = atomicSnapshot
        val sameBinding = current.accountRef == accountRef && current.runtimeGeneration == runtimeGeneration
        if (accountRef != null && sameBinding && current.status != TrustedFetchLoadStatus.Failed) return
        reload(accountRef, runtimeGeneration, load = load)
    }

    /** Forces a fresh authoritative MDK read for [accountRef] and [runtimeGeneration]. */
    fun reload(
        accountRef: String?,
        runtimeGeneration: Int,
        preserveOnSameBinding: Boolean = false,
        load: suspend (String) -> TrustedFetchNativeState,
    ) {
        loadJob?.cancel()
        loadJob = null
        bindingGeneration.incrementAndGet()
        val token = loadGeneration.incrementAndGet()
        if (accountRef.isNullOrBlank()) {
            publish(TrustedFetchPolicySnapshot(accountRef = null, runtimeGeneration = runtimeGeneration))
            return
        }
        val current = atomicSnapshot
        val keepValues =
            preserveOnSameBinding &&
                current.accountRef == accountRef &&
                current.runtimeGeneration == runtimeGeneration
        publish(
            TrustedFetchPolicySnapshot(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                status = TrustedFetchLoadStatus.Loading,
                senderAudience = if (keepValues) current.senderAudience else AutoFetchSenderAudienceFfi.ALL_MEMBERS,
                trustedSenders = if (keepValues) current.trustedSenders else emptySet(),
            ),
        )
        loadJob =
            scope.launch {
                val result =
                    try {
                        Result.success(load(accountRef))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (
                        @Suppress("TooGenericExceptionCaught") error: Exception,
                    ) {
                        Result.failure(error)
                    }
                if (loadGeneration.get() != token) return@launch
                val latest = atomicSnapshot
                if (latest.accountRef != accountRef || latest.runtimeGeneration != runtimeGeneration) return@launch
                result.fold(
                    onSuccess = { loaded ->
                        val normalized = loaded.trustedSenders.mapNotNull(::normalizeTrustedSenderHex).toSet()
                        publish(
                            latest.copy(
                                status = TrustedFetchLoadStatus.Ready,
                                senderAudience = loaded.policy.senderAudience,
                                trustedSenders = normalized,
                            ),
                        )
                    },
                    onFailure = {
                        publish(latest.copy(status = TrustedFetchLoadStatus.Failed))
                    },
                )
            }
    }

    /** Stops in-flight reads and clears transient view state on shell release. */
    fun stop() {
        bindingGeneration.incrementAndGet()
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        publish(TrustedFetchPolicySnapshot())
    }

    /** Installs a deterministic snapshot directly in tests without native FFI. */
    internal fun installForTest(
        accountRef: String,
        runtimeGeneration: Int = 0,
        status: TrustedFetchLoadStatus = TrustedFetchLoadStatus.Ready,
        senderAudience: AutoFetchSenderAudienceFfi = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
        trustedSenders: Set<String> = emptySet(),
    ) {
        bindingGeneration.incrementAndGet()
        loadGeneration.incrementAndGet()
        loadJob?.cancel()
        loadJob = null
        publish(
            TrustedFetchPolicySnapshot(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                status = status,
                senderAudience = senderAudience,
                trustedSenders = trustedSenders.mapNotNull(::normalizeTrustedSenderHex).toSet(),
            ),
        )
    }

    /**
     * Tracks an audience write for [accountRef], returning null when another audience write is already in flight,
     * a non-negative binding token when tracked on the active snapshot, or [UNTRACKED_WRITE_TOKEN] when unbound.
     */
    internal fun tryBeginAudienceWrite(
        accountRef: String,
        runtimeGeneration: Int,
    ): Long? {
        val current = atomicSnapshot
        return when {
            current.accountRef != accountRef || current.runtimeGeneration != runtimeGeneration -> UNTRACKED_WRITE_TOKEN
            current.savingAudience -> null
            else -> {
                publish(current.copy(savingAudience = true))
                bindingGeneration.get()
            }
        }
    }

    /**
     * Tracks a single-sender write for [accountRef], returning null when a conflicting write is already in flight,
     * a non-negative binding token when tracked on the active snapshot, or [UNTRACKED_WRITE_TOKEN] when unbound.
     */
    internal fun tryBeginSenderWrite(
        accountRef: String,
        runtimeGeneration: Int,
        senderHex: String,
    ): Long? {
        val current = atomicSnapshot
        return when {
            current.accountRef != accountRef || current.runtimeGeneration != runtimeGeneration -> UNTRACKED_WRITE_TOKEN
            current.clearingAll || senderHex in current.busySenders -> null
            else -> {
                publish(current.copy(busySenders = current.busySenders + senderHex))
                bindingGeneration.get()
            }
        }
    }

    /**
     * Completes a single-sender trust write fenced by [writeToken], updating membership only on Ready authoritative
     * success and returning true when an authoritative MDK re-read is needed.
     */
    internal fun finishSenderWrite(
        accountRef: String,
        runtimeGeneration: Int,
        writeToken: Long,
        senderHex: String,
        appliedTrusted: Boolean?,
    ): Boolean =
        completeWrite(accountRef, runtimeGeneration, writeToken, succeeded = appliedTrusted != null) { current, ok ->
            val nextSenders =
                when {
                    !ok -> current.trustedSenders
                    appliedTrusted == true -> current.trustedSenders + senderHex
                    else -> current.trustedSenders - senderHex
                }
            current.copy(trustedSenders = nextSenders, busySenders = current.busySenders - senderHex)
        }

    /**
     * Tracks a clear-all write for [accountRef], returning null when a clear-all or sender write is already in flight,
     * a non-negative binding token when tracked on the active snapshot, or [UNTRACKED_WRITE_TOKEN] when unbound.
     */
    internal fun tryBeginClearAll(
        accountRef: String,
        runtimeGeneration: Int,
    ): Long? {
        val current = atomicSnapshot
        return when {
            current.accountRef != accountRef || current.runtimeGeneration != runtimeGeneration -> UNTRACKED_WRITE_TOKEN
            current.clearingAll || current.busySenders.isNotEmpty() -> null
            else -> {
                publish(current.copy(clearingAll = true))
                bindingGeneration.get()
            }
        }
    }

    /**
     * Completes a tracked write fenced by [writeToken], applying [update] when Ready and [succeeded],
     * and returning true when an authoritative MDK re-read is needed.
     */
    internal fun completeWrite(
        accountRef: String,
        runtimeGeneration: Int,
        writeToken: Long,
        succeeded: Boolean,
        update: (TrustedFetchPolicySnapshot, Boolean) -> TrustedFetchPolicySnapshot,
    ): Boolean {
        val current = atomicSnapshot
        val sameBinding = current.accountRef == accountRef && current.runtimeGeneration == runtimeGeneration
        return when {
            writeToken == UNTRACKED_WRITE_TOKEN -> sameBinding
            !sameBinding -> false
            bindingGeneration.get() != writeToken -> true
            else -> {
                val applyLocally = succeeded && current.status == TrustedFetchLoadStatus.Ready
                publish(update(current, applyLocally))
                !applyLocally
            }
        }
    }

    /**
     * Evaluates foreground automatic-download trust state for [senderPubkeyHex] on [accountRef], failing closed with
     * [AutomaticAttachmentHold.TrustPolicyUnavailable] when the bound mirror belongs to another account or is not
     * Ready, or [AutomaticAttachmentHold.UntrustedSender] when restricted mode blocks [senderPubkeyHex]. Own messages
     * are never held.
     */
    fun automaticTrustHoldFor(
        accountRef: String?,
        selfAccountIdHex: String?,
        senderPubkeyHex: String?,
    ): AutomaticAttachmentHold? {
        val state = composeSnapshot.let { atomicSnapshot }
        if (accountRef.isNullOrBlank()) return null
        val sender = normalizeTrustedSenderHex(senderPubkeyHex)
        val self = normalizeTrustedSenderHex(selfAccountIdHex)
        val isSelf = sender != null && self != null && sender == self
        return when {
            isSelf -> null
            state.accountRef == null -> null
            state.accountRef != accountRef -> AutomaticAttachmentHold.TrustPolicyUnavailable
            state.status != TrustedFetchLoadStatus.Ready -> AutomaticAttachmentHold.TrustPolicyUnavailable
            !state.isRestricted -> null
            sender == null || sender !in state.trustedSenders -> AutomaticAttachmentHold.UntrustedSender
            else -> null
        }
    }

    private companion object {
        const val UNTRACKED_WRITE_TOKEN: Long = -1L
    }

    private fun publish(next: TrustedFetchPolicySnapshot) {
        atomicSnapshot = next
        Snapshot.withMutableSnapshot { composeSnapshot = next }
    }
}

/**
 * Whether [senderPubkeyHex] is currently blocked from automatic attachment downloads for [accountRef]
 * under the loaded restricted audience. Own messages are never treated as untrusted senders.
 */
internal fun TrustedFetchPolicyMirror.isSenderUntrustedForAutoDownload(
    accountRef: String?,
    selfAccountIdHex: String?,
    senderPubkeyHex: String?,
): Boolean {
    val hold = automaticTrustHoldFor(accountRef, selfAccountIdHex, senderPubkeyHex)
    return hold == AutomaticAttachmentHold.UntrustedSender
}

/** Reads an account's durable automatic fetch policy and trusted senders from MDK. */
internal suspend fun MarmotInterface.readTrustedFetchState(accountRef: String): TrustedFetchNativeState =
    TrustedFetchNativeState(
        policy = automaticFetchPolicy(accountRef),
        trustedSenders = trustedFetchSenders(accountRef),
    )

/**
 * Updates only `senderAudience` on [accountRef]'s durable `AutomaticFetchPolicyFfi`, serialized with
 * [NativeAttachmentPermissions.lockPolicy] so concurrent network-category refreshes cannot clobber it.
 */
internal suspend fun MarmotInterface.updateSenderAudienceSerialized(
    permissions: NativeAttachmentPermissions,
    accountRef: String,
    audience: AutoFetchSenderAudienceFfi,
): AutomaticFetchPolicyFfi =
    permissions.lockPolicy {
        val current = automaticFetchPolicy(accountRef)
        val updated = current.copy(senderAudience = audience)
        if (updated != current) setAutomaticFetchPolicy(accountRef, updated)
        updated
    }

/** Binds the runtime trusted-fetch mirror to [accountRef] when a Marmot runtime is attached. */
internal fun WhiteNoiseAppState.syncTrustedFetchPolicy(accountRef: String?) {
    val generation = runtimeGeneration
    if (accountRef.isNullOrBlank()) {
        runtimeMirrors.trustedFetch.bind(null, generation) { error("no account") }
        return
    }
    if (marmotOrNull() == null) return
    runtimeMirrors.trustedFetch.bind(accountRef, generation) { ref ->
        marmotIo { readTrustedFetchState(ref) }
    }
}

/** Forces a fresh read of [accountRef]'s trusted-fetch policy and sender allowlist from MDK. */
internal fun WhiteNoiseAppState.refreshTrustedFetchPolicy(
    accountRef: String?,
    preserveOnSameBinding: Boolean = false,
) {
    val generation = runtimeGeneration
    if (accountRef.isNullOrBlank()) {
        runtimeMirrors.trustedFetch.reload(null, generation) { error("no account") }
        return
    }
    if (marmotOrNull() == null) {
        runtimeMirrors.trustedFetch.reload(accountRef, generation, preserveOnSameBinding) {
            error("runtime unavailable")
        }
        return
    }
    runtimeMirrors.trustedFetch.reload(accountRef, generation, preserveOnSameBinding) { ref ->
        marmotIo { readTrustedFetchState(ref) }
    }
}

private suspend fun WhiteNoiseAppState.runTrackedTrustWrite(
    accountRef: String,
    finish: (Boolean) -> Boolean,
    write: suspend () -> Unit,
): Boolean {
    var finished = false
    try {
        val saved = runCatchingCancellable { write() }.isSuccess
        finished = true
        if (finish(saved)) refreshTrustedFetchPolicy(accountRef, preserveOnSameBinding = true)
        return saved
    } finally {
        if (!finished && finish(false)) refreshTrustedFetchPolicy(accountRef, preserveOnSameBinding = true)
    }
}

/**
 * Persists [audience] in MDK for [accountRef], revoking stale in-flight automatic approvals under MDK's
 * contract, and updates the mirror only when the write succeeds for the active binding.
 */
internal suspend fun WhiteNoiseAppState.setAutomaticFetchSenderAudience(
    accountRef: String,
    audience: AutoFetchSenderAudienceFfi,
): Boolean {
    val generation = runtimeGeneration
    val mirror = runtimeMirrors.trustedFetch
    val engine = marmotOrNull()
    val token = engine?.let { mirror.tryBeginAudienceWrite(accountRef, generation) } ?: return false
    return runTrackedTrustWrite(
        accountRef = accountRef,
        finish = { saved ->
            mirror.completeWrite(accountRef, generation, token, succeeded = saved) { current, ok ->
                current.copy(
                    senderAudience = if (ok) audience else current.senderAudience,
                    savingAudience = false,
                )
            }
        },
    ) {
        marmotIo {
            engine.updateSenderAudienceSerialized(
                permissions = attachmentPermissionRefresh.permissions,
                accountRef = accountRef,
                audience = audience,
            )
        }
    }
}

/**
 * Adds or removes [senderPubkeyHex] in MDK's private per-account trusted-sender allowlist for [accountRef].
 * Removing trust immediately revokes in-flight automatic approvals in MDK while keeping already-local files.
 */
internal suspend fun WhiteNoiseAppState.setTrustedFetchSender(
    accountRef: String,
    senderPubkeyHex: String,
    trusted: Boolean,
): Boolean {
    val normalized = normalizeTrustedSenderHex(senderPubkeyHex)
    val generation = runtimeGeneration
    val mirror = runtimeMirrors.trustedFetch
    val token =
        if (normalized != null && marmotOrNull() != null) {
            mirror.tryBeginSenderWrite(accountRef, generation, normalized)
        } else {
            null
        } ?: return false
    return runTrackedTrustWrite(
        accountRef = accountRef,
        finish = { saved ->
            mirror.finishSenderWrite(
                accountRef,
                generation,
                token,
                requireNotNull(normalized),
                appliedTrusted = trusted.takeIf { saved },
            )
        },
    ) {
        marmotIo { setTrustedFetchSender(accountRef, requireNotNull(normalized), trusted) }
    }
}

/** Clears every trusted sender for [accountRef] in MDK, revoking in-flight automatic approvals. */
internal suspend fun WhiteNoiseAppState.clearTrustedFetchSenders(accountRef: String): Boolean {
    val generation = runtimeGeneration
    val mirror = runtimeMirrors.trustedFetch
    val token = marmotOrNull()?.let { mirror.tryBeginClearAll(accountRef, generation) } ?: return false
    return runTrackedTrustWrite(
        accountRef = accountRef,
        finish = { saved ->
            mirror.completeWrite(accountRef, generation, token, succeeded = saved) { current, ok ->
                current.copy(
                    trustedSenders = if (ok) emptySet() else current.trustedSenders,
                    clearingAll = false,
                )
            }
        },
    ) {
        marmotIo { clearTrustedFetchSenders(accountRef) }
    }
}

/**
 * Evaluates MDK's authoritative sender-audience and trusted-sender policy for durable automatic work.
 * Fails closed with [AutomaticAttachmentHold.TrustPolicyUnavailable] if the native policy cannot be read,
 * and returns [AutomaticAttachmentHold.UntrustedSender] when restricted mode blocks [senderAccountIdHex].
 */
@Suppress("ReturnCount")
internal suspend fun WhiteNoiseAppState.automaticAttachmentTrustedSenderHold(
    accountRef: String,
    senderAccountIdHex: String?,
    requireSender: Boolean = false,
): AutomaticAttachmentHold? {
    val policy =
        runCatchingCancellable { marmotIo { automaticFetchPolicy(accountRef) } }.getOrNull()
            ?: return AutomaticAttachmentHold.TrustPolicyUnavailable
    if (policy.senderAudience != AutoFetchSenderAudienceFfi.TRUSTED_ONLY) return null
    val sender = normalizeTrustedSenderHex(senderAccountIdHex)
    if (sender == null) {
        return if (requireSender) AutomaticAttachmentHold.UntrustedSender else null
    }
    val selfHex =
        accounts
            .firstOrNull { it.label == accountRef }
            ?.accountIdHex
            ?.let(::normalizeTrustedSenderHex)
    if (selfHex != null && sender == selfHex) return null
    val trusted =
        runCatchingCancellable { marmotIo { trustedFetchSenders(accountRef) } }.getOrNull()
            ?: return AutomaticAttachmentHold.TrustPolicyUnavailable
    if (trusted.any { normalizeTrustedSenderHex(it) == sender }) return null
    // Re-verify audience after reading the allowlist so an All-senders + remove sequence cannot return a torn denial.
    val confirmedPolicy =
        runCatchingCancellable { marmotIo { automaticFetchPolicy(accountRef) } }.getOrNull()
            ?: return AutomaticAttachmentHold.TrustPolicyUnavailable
    return if (confirmedPolicy.senderAudience == AutoFetchSenderAudienceFfi.TRUSTED_ONLY) {
        AutomaticAttachmentHold.UntrustedSender
    } else {
        null
    }
}
