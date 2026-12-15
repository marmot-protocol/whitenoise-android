package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.Nip46ErrorFfi
import dev.ipf.marmotkit.Nip46SessionFfiInterface
import dev.ipf.marmotkit.Nip46StateFfi
import dev.ipf.marmotkit.Nip46StatusFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * In-memory handles to the MDK-owned NIP-46 sessions of this runtime's remote-signer accounts, keyed by account id.
 * MDK persists and restores the sessions; this holds only the handles it returned and their last display status,
 * so nothing here survives the runtime that owns them. Callers write only for the app's current runtime; status is
 * published through a thread-safe flow that Compose collects.
 */
internal class RemoteSignerAccounts {
    private val sessions = HashMap<String, Nip46SessionFfiInterface>()
    private var owner: Any? = null
    private val published = MutableStateFlow<Map<String, RemoteSignerAccountStatus>>(emptyMap())

    /** Display status per remote-signer account id. */
    val statuses: StateFlow<Map<String, RemoteSignerAccountStatus>> = published.asStateFlow()

    /** How many screens collect [statuses]; the watcher sleeps while none does. */
    val observers: StateFlow<Int>
        get() = published.subscriptionCount

    /** The status watcher; at most one runs per app state. */
    var watcher: Job? = null

    /** The last status read for [accountIdHex], or null when it is not a remote-signer account. */
    fun status(accountIdHex: String?): RemoteSignerAccountStatus? = accountIdHex?.let { published.value[it] }

    @Synchronized
    fun session(accountIdHex: String?): Nip46SessionFfiInterface? = accountIdHex?.let { sessions[it] }

    /** [accountIdHex]'s handle only while [runtime] still owns this store; a replaced runtime gets nothing. */
    @Synchronized
    fun session(
        runtime: Any,
        accountIdHex: String,
    ): Nip46SessionFfiInterface? = sessions[accountIdHex].takeIf { owner === runtime }

    @get:Synchronized
    val hasSessions: Boolean
        get() = sessions.isNotEmpty()

    /** Records [session] for [accountIdHex] on current [runtime]; a new runtime first drops the previous handles. */
    @Synchronized
    fun adopt(
        runtime: Any,
        accountIdHex: String,
        session: Nip46SessionFfiInterface,
    ) {
        claim(runtime)
        sessions[accountIdHex] = session
        publish(accountIdHex, session.status().toAccountStatus())
    }

    /** Shows [health] for an account whose session could not be resumed or was detached; no handle is kept. */
    @Synchronized
    fun markWithoutSession(
        runtime: Any,
        accountIdHex: String,
        health: RemoteSignerHealth,
    ) {
        claim(runtime)
        sessions.remove(accountIdHex)
        publish(accountIdHex, RemoteSignerAccountStatus(health))
    }

    @Synchronized
    fun forget(accountIdHex: String) {
        sessions.remove(accountIdHex)
        published.update { it - accountIdHex }
    }

    /** Drops every handle once a different, live [runtime] replaced theirs; a momentarily absent runtime keeps them. */
    @Synchronized
    fun retainRuntime(runtime: Any?) {
        if (runtime != null && owner != null && owner !== runtime) clear()
    }

    /** Re-reads every session's local status; MDK serves it without network access. */
    fun refresh() {
        val snapshot = synchronized(this) { sessions.toMap() }
        snapshot.forEach { (account, session) ->
            val next = session.status().toAccountStatus()
            synchronized(this) { if (sessions[account] === session) publish(account, next) }
        }
    }

    private fun claim(runtime: Any) {
        if (owner !== runtime) clear()
        owner = runtime
    }

    private fun publish(
        accountIdHex: String,
        status: RemoteSignerAccountStatus,
    ) {
        published.update { current ->
            if (current[accountIdHex] == status) current else current + (accountIdHex to status)
        }
    }

    private fun clear() {
        sessions.clear()
        published.value = emptyMap()
        owner = null
    }
}

/**
 * What White Noise shows for one remote-signer (NIP-46) account. MDK owns the session, transport, credentials and
 * grant policy; this is only a display projection of its local status snapshot.
 */
internal enum class RemoteSignerHealth {
    /** Paired and either connected or idle until the next signing request. */
    Paired,
    Connecting,
    Reconnecting,

    /** The signer asked for an extra approval step in the browser. */
    ApprovalNeeded,

    /** The required permission set changed; the user must review it again before signing resumes. */
    PermissionReview,

    /** The signer or its relays did not answer. */
    Unreachable,

    /** The signer declined the last request. */
    Declined,

    /** The connection was interrupted; reconnecting or pairing again restores signing. */
    Disconnected,

    /** This device's pairing was revoked or ended; pairing again restores signing. */
    PairingEnded,
    ;

    /** Whether the account needs the user's help before it can sign again. */
    val needsAttention: Boolean
        get() = this !in setOf(Paired, Connecting, Reconnecting)

    /** Whether a pairing exists to disconnect; an ended pairing can only be paired again. */
    val canDisconnect: Boolean
        get() = this != PairingEnded
}

/** One account's signer status; [authUrl] and [requestId] belong to [generation] only. */
internal data class RemoteSignerAccountStatus(
    val health: RemoteSignerHealth,
    val authUrl: String? = null,
    val requestId: String? = null,
    val generation: ULong = 0u,
)

/** Maps MDK's typed local status, without keys or URIs, to the account's display health. */
internal fun Nip46StatusFfi.toAccountStatus(): RemoteSignerAccountStatus {
    val health =
        when (state) {
            Nip46StateFfi.READY -> RemoteSignerHealth.Paired
            Nip46StateFfi.CONNECTING, Nip46StateFfi.LISTENING -> RemoteSignerHealth.Connecting
            Nip46StateFfi.RECONNECTING -> RemoteSignerHealth.Reconnecting
            Nip46StateFfi.APPROVAL ->
                if (authUrl != null && requestId != null) {
                    RemoteSignerHealth.ApprovalNeeded
                } else {
                    RemoteSignerHealth.Connecting
                }
            Nip46StateFfi.PERMISSION_APPROVAL -> RemoteSignerHealth.PermissionReview
            Nip46StateFfi.DISCONNECTED -> RemoteSignerHealth.Disconnected
            Nip46StateFfi.CANCELLED, Nip46StateFfi.LOGGED_OUT -> RemoteSignerHealth.PairingEnded
            Nip46StateFfi.UNAVAILABLE -> lastError.toHealth()
        }
    return if (health == RemoteSignerHealth.ApprovalNeeded) {
        RemoteSignerAccountStatus(health, authUrl, requestId, generation)
    } else {
        RemoteSignerAccountStatus(health, generation = generation)
    }
}

/** An idle restored session has no error; it connects on the next signing request. */
private fun Nip46ErrorFfi?.toHealth(): RemoteSignerHealth =
    when (this) {
        null -> RemoteSignerHealth.Paired
        is Nip46ErrorFfi.Rejected -> RemoteSignerHealth.Declined
        is Nip46ErrorFfi.PermissionApprovalRequired -> RemoteSignerHealth.PermissionReview
        is Nip46ErrorFfi.LoggedOut, is Nip46ErrorFfi.Cancelled -> RemoteSignerHealth.PairingEnded
        is Nip46ErrorFfi.Disconnected, is Nip46ErrorFfi.Mismatch -> RemoteSignerHealth.Disconnected
        else -> RemoteSignerHealth.Unreachable
    }

/** Screen-scoped complete reaction snapshot; a chip's bounded preview never enters this state. */
internal class ReactionDetailsState {
    var participants by mutableStateOf<List<ReactionParticipant>?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set

    /** A successfully settled snapshot, including an authoritative empty result. */
    val ready: Boolean
        get() = !loading && !failed && participants != null
    private var generation = 0L

    /** Replaces the snapshot only if this read still owns the open sheet's latest request. */
    suspend fun refresh(read: suspend () -> List<ReactionParticipant>) {
        val request = ++generation
        loading = true
        failed = false
        try {
            runCatchingException {
                val result = read()
                currentCoroutineContext().ensureActive()
                if (request == generation) participants = result
            }.onFailure {
                if (request == generation) failed = true
            }
        } finally {
            if (request == generation) loading = false
        }
    }
}

/** Applies pending own changes to a complete MDK snapshot while preserving every other reactor. */
internal fun reactionDetailsParticipants(
    confirmed: List<ReactionParticipant>,
    mine: String?,
    changes: Collection<OptimisticReactionChange>,
    now: ULong,
): List<ReactionParticipant> {
    val participants = confirmed.toMutableList()
    if (mine != null) {
        changes.forEach { change ->
            participants.removeAll { it.sender.equals(mine, ignoreCase = true) && it.emoji == change.emoji }
            if (change.add) participants += ReactionParticipant(mine, change.emoji, now)
        }
    }
    return participants.sortedWith(
        compareBy<ReactionParticipant> { !it.sender.equals(mine, ignoreCase = true) }
            .thenBy { it.reactedAt }
            .thenBy { it.sender.lowercase() }
            .thenBy { it.emoji },
    )
}

private const val RETAINED_ATTEMPTS = 20
private const val HISTORY_SECONDS = 7 * 24 * 60 * 60
private const val MISSED_LINK_READ_RETRY_MS = 1_000L
private const val MILLIS_PER_SECOND = 1_000L

internal class DeviceLinkRequestRecords(
    context: Context,
) {
    val unanswered = DeviceLinkRequestHistory(context)
    val attempts = DeviceLinkAttemptHistory(context)
}

/** A native prompt this installation reviewed or saw end without review. */
internal data class DeviceLinkAttempt(
    val id: String,
    val requestedAtSeconds: Long,
    val reviewed: Boolean,
)

/** Passive history from MDK snapshots, scoped to this installation and its signed-in profiles. */
@Stable
internal class DeviceLinkAttemptHistory(
    context: Context,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
) {
    private val lock = Any()
    private val pendingRemovedAccounts = mutableSetOf<String>()
    private val preferences = context.getSharedPreferences("missed_device_links", Context.MODE_PRIVATE)
    private var attempts by mutableStateOf(
        preferences.all.mapValues { (_, stored) -> (stored as? Set<*>).orEmpty().mapNotNull(::decodeAttempt) },
    )

    fun missed(accountRef: String): List<DeviceLinkAttempt> {
        val stored = attempts[accountRef].orEmpty()
        return recent(stored).filterNot { it.reviewed }
    }

    /** Marks matching stored or cached accounts for durable commit even if async observe evicts them first. */
    fun markPendingRemoval(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            pendingRemovedAccounts.addAll(preferences.all.keys.filter(removeAccount))
            pendingRemovedAccounts.addAll(attempts.keys.filter(removeAccount))
        }
    }

    fun forget(accountRef: String) =
        synchronized(lock) {
            val staleKeys = preferences.all.keys.filter { it == accountRef }
            val toRemove = staleKeys + pendingRemovedAccounts
            val next = attempts - accountRef
            if (toRemove.isEmpty() && next == attempts) return@synchronized
            val editor = preferences.edit()
            toRemove.forEach(editor::remove)
            val saved = editor.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(staleKeys)
                pendingRemovedAccounts.add(accountRef)
            }
            attempts = next
        }

    /** Durably removes stored and in-memory attempt history for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val staleKeys = preferences.all.keys.filter(removeAccount)
            val toRemove = staleKeys + pendingRemovedAccounts
            val next = attempts.filterKeys { !removeAccount(it) }
            if (toRemove.isEmpty() && next == attempts) return
            val editor = preferences.edit()
            toRemove.forEach(editor::remove)
            val saved = editor.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
                attempts = next
            } else {
                pendingRemovedAccounts.addAll(staleKeys)
                attempts = next
                error("missed device link cleanup not saved")
            }
        }
    }

    fun reviewed(request: DeviceLinkRequest) {
        synchronized(lock) {
            val entry = DeviceLinkAttempt(request.promptId, request.requestedAtSeconds, reviewed = true)
            val previous = attempts[request.accountRef].orEmpty()
            val updated = recent(listOf(entry) + previous.filterNot { it.id == entry.id })
            updateLocked(attempts + (request.accountRef to updated))
        }
    }

    fun observe(
        snapshots: Map<String, DeviceLinkSnapshotFfi>,
        watchedAccounts: Set<String>,
    ) {
        synchronized(lock) {
            val next = attempts.filterKeys { it in watchedAccounts }.toMutableMap()
            for ((account, snapshot) in snapshots.filterKeys { it in watchedAccounts }) {
                val previous = next[account].orEmpty()
                val known = previous.mapTo(mutableSetOf(), DeviceLinkAttempt::id)
                val expired =
                    snapshot.prompts.mapNotNull { prompt ->
                        val reason = (prompt.state as? DeviceLinkPromptStateFfi.Ended)?.reason
                        if (reason == DeviceLinkEndReasonFfi.TIMED_OUT && known.add(prompt.promptId)) {
                            DeviceLinkAttempt(prompt.promptId, prompt.requestedAt.toLong(), reviewed = false)
                        } else {
                            null
                        }
                    }
                val kept = recent(previous + expired)
                if (kept.isNotEmpty()) next[account] = kept else next.remove(account)
            }
            updateLocked(next)
        }
    }

    private fun recent(attempts: List<DeviceLinkAttempt>): List<DeviceLinkAttempt> {
        val now = nowSeconds()
        return attempts
            .filter { now - it.requestedAtSeconds in 0..HISTORY_SECONDS }
            .sortedByDescending(DeviceLinkAttempt::requestedAtSeconds)
            .take(RETAINED_ATTEMPTS)
    }

    private fun updateLocked(next: Map<String, List<DeviceLinkAttempt>>) {
        if (next == attempts) return
        val removedByApply = (preferences.all.keys + attempts.keys) - next.keys
        pendingRemovedAccounts.removeAll(next.keys)
        pendingRemovedAccounts.addAll(removedByApply)
        val editor = preferences.edit().clear()
        next.forEach { (account, entries) ->
            editor.putStringSet(
                account,
                entries.mapTo(mutableSetOf()) { "${it.requestedAtSeconds}:${it.reviewed}:${it.id}" },
            )
        }
        editor.apply()
        attempts = next
    }
}

/** Records terminal snapshots even while the shell is stopped but the native worker is still running. */
internal suspend fun WhiteNoiseAppState.refreshMissedDeviceLinkAttempts(accountRef: String) {
    val watchedAccount = accounts.firstOrNull { it.label == accountRef && it.tracksDeviceLinkAttempts() }
    if (!linkedDevicesAvailable() || watchedAccount == null) return
    val generation = runtimeGeneration
    val snapshot = readDeviceLinkAttemptsWithRetry(accountRef, generation) ?: return
    val watched = accounts.filter(AccountSummaryFfi::tracksDeviceLinkAttempts)
    val stillWatched = watched.any { it.label == accountRef && it.accountIdHex == watchedAccount.accountIdHex }
    if (generation == runtimeGeneration && stillWatched) {
        deviceLinkRequests.attempts?.observe(mapOf(accountRef to snapshot), watched.mapTo(mutableSetOf()) { it.label })
    }
}

/** Recovers terminal prompts still retained by MDK after account loading or reconnecting the event stream. */
internal suspend fun WhiteNoiseAppState.refreshAllMissedDeviceLinkAttempts() {
    accounts.filter(AccountSummaryFfi::tracksDeviceLinkAttempts).forEach { refreshMissedDeviceLinkAttempts(it.label) }
}

// Reading the pairing snapshot can drive the protocol and ask an external signer to approve work.
private fun AccountSummaryFfi.tracksDeviceLinkAttempts(): Boolean = localSigning && signInAlertsApply(this)

private suspend fun WhiteNoiseAppState.readDeviceLinkAttemptsWithRetry(
    accountRef: String,
    generation: Int,
): DeviceLinkSnapshotFfi? =
    readDeviceLinkAttempts(accountRef) ?: run {
        delay(MISSED_LINK_READ_RETRY_MS)
        if (generation == runtimeGeneration) readDeviceLinkAttempts(accountRef) else null
    }

private suspend fun WhiteNoiseAppState.readDeviceLinkAttempts(accountRef: String): DeviceLinkSnapshotFfi? =
    runCatchingCancellable { marmotIo { deviceLinkSnapshot(accountRef) } }.getOrNull()

private fun decodeAttempt(stored: Any?): DeviceLinkAttempt? {
    val fields = (stored as? String)?.split(':', limit = 3).orEmpty()
    val time = fields.firstOrNull()?.toLongOrNull()
    val reviewed = fields.getOrNull(1)?.toBooleanStrictOrNull()
    val id = fields.getOrNull(2)?.takeIf(String::isNotEmpty)
    return if (time != null && reviewed != null && id != null) DeviceLinkAttempt(id, time, reviewed) else null
}
