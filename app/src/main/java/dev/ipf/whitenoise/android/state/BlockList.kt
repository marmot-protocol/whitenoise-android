package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.MdkReferenceDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Runtime-wide live mirrors of MDK summaries that outlive individual screens. */
internal class RuntimeMirrors(
    preferences: SharedPreferences,
    val attention: AccountAttentionMirror = AccountAttentionMirror(),
    val blocks: BlockListMirror = BlockListMirror(),
    val trustedFetch: TrustedFetchPolicyMirror = TrustedFetchPolicyMirror(),
    val teamReporting: TeamReportingMirror = TeamReportingMirror(),
    /** Chats already told a rewind restore failed, per account, so a repeat is not shown twice. Main thread only. */
    val shownRewindRestoreFailures: ShownQueuedRefusals = ShownQueuedRefusals(),
    val messageReports: MessageReportRegistry = MessageReportRegistry(),
    val offWindowEvents: OffWindowChatEvents = OffWindowChatEvents(),
    currentRuntimeGeneration: () -> Int,
) {
    val groupSync = GroupSyncStatus(currentRuntimeGeneration = currentRuntimeGeneration)

    // Background work can use these holders before any screen does. They exist from the start because a screen that is
    // already being composed crashes when it reads Compose state another thread created after that composition began.
    val agentMessageTargets = AgentMessageTargetPreferences(preferences)
    val hiddenMessageStoreRecovery = HiddenMessageStoreRecovery()
    val externalTreeInviteOwners = PendingExternalTreeInviteOwners()
    val agentHistoryScans = AgentHistoryScans()

    /** Advances on each runtime publication, the first attach included, which `runtimeGeneration` does not cover. */
    val externalTreeInviteRuntime = mutableIntStateOf(0)

    /** Creates Compose state as it loads. Holding it here loads it before background work can. */
    val referenceDecoder = MdkReferenceDecoder
}

/** Outcome of a block or unblock request, as the UI must present it. */
internal enum class BlockOutcome {
    /** MDK confirmed the new block state. */
    Confirmed,

    /** MDK stored the intent but could not confirm publication; retrying the same request reconciles it. */
    Uncertain,

    /** The account's block list cannot be read or written right now. */
    Unavailable,

    /** Every relay refused the updated block list for size; nothing changed and retrying cannot help. */
    TooLarge,

    /** Any other failure; nothing changed. */
    Failed,
}

/** Atomic view of mirror binding, availability, revision, and normalized blocked keys for off-main reads. */
private data class BlockListStateSnapshot(
    val accountRef: String? = null,
    val users: List<BlockedUserFfi> = emptyList(),
    val revision: ULong? = null,
    val available: Boolean = true,
    val blockedIds: Set<String> = emptySet(),
)

/**
 * Mirrors one account's live block list. Blocking keeps history and existing DMs, hides blocked authors
 * through MDK's presentation APIs and refuses user-authored sends in those DMs; this mirror only answers
 * "is this account blocked" for the active account and lists blocked users for settings.
 */
internal class BlockListMirror {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /** The runtime the running mirror reads, so a later runtime replaces it. */
    private var owner: Any? = null

    @Volatile
    private var atomicSnapshot = BlockListStateSnapshot()
    private var composeSnapshot by mutableStateOf(BlockListStateSnapshot())

    /** Told which account's list became usable, on its first load or after it was unavailable, not on later updates. */
    var onListReady: (accountRef: String) -> Unit = {}

    /** Account whose list is mirrored, or null when no account is bound. */
    val accountRef: String? get() = composeSnapshot.accountRef

    /** Blocked users of the bound account, in MDK's order; empty until the first replacement arrives. */
    val users: List<BlockedUserFfi> get() = composeSnapshot.users

    /** Revision of the newest installed replacement. */
    val revision: ULong? get() = composeSnapshot.revision

    /** False after MDK reported the list unavailable; the UI renders that state instead of "nobody blocked". */
    val available: Boolean get() = composeSnapshot.available

    /** Whether [userAccountIdHex] is blocked by the bound account. */
    fun isBlocked(userAccountIdHex: String): Boolean {
        val normalized = userAccountIdHex.lowercase(Locale.ROOT)
        return normalized in atomicSnapshot.blockedIds
    }

    /** [accountRef]'s answer for [userAccountIdHex] once this mirror holds an available list for it, else null. */
    fun blockedOrNull(
        accountRef: String?,
        userAccountIdHex: String?,
    ): Boolean? {
        val snapshot = atomicSnapshot
        val bound =
            snapshot.available &&
                accountRef != null &&
                accountRef == snapshot.accountRef &&
                snapshot.revision != null
        return if (bound && userAccountIdHex != null) {
            userAccountIdHex.lowercase(Locale.ROOT) in snapshot.blockedIds
        } else {
            null
        }
    }

    /**
     * Classifies [userAccountIdHex]'s live block-list state for [accountRef] into an [AutomaticAttachmentHold],
     * returning [AutomaticAttachmentHold.BlockStateUnavailable] when the mirror is unavailable or unresolved,
     * [AutomaticAttachmentHold.BlockedSender] when [userAccountIdHex] is blocked, or null when permitted.
     * Subscribes Compose readers via [composeSnapshot] while evaluating against the single atomic snapshot.
     */
    fun automaticHoldFor(
        accountRef: String?,
        userAccountIdHex: String?,
    ): AutomaticAttachmentHold? {
        val snapshot = composeSnapshot.let { atomicSnapshot }
        val candidate = userAccountIdHex?.trim()?.takeIf { it.isNotEmpty() }
        val mismatch = snapshot.accountRef == null || accountRef == null || snapshot.accountRef != accountRef
        val pendingSnapshot = snapshot.revision == null
        return when {
            !snapshot.available || mismatch || pendingSnapshot -> AutomaticAttachmentHold.BlockStateUnavailable
            candidate != null && candidate.lowercase(Locale.ROOT) in snapshot.blockedIds ->
                AutomaticAttachmentHold.BlockedSender
            else -> null
        }
    }

    /**
     * Whether [userAccountIdHex] should be treated as blocked for [accountRef] from this live mirror alone.
     *
     * Fails closed (`true`) when the mirror is unbound, unavailable, missing a loaded revision, or bound to a
     * different account, so cold-start, released-shell, and account-switch races never initiate unconsented
     * remote fetches before the authoritative block list lands.
     */
    fun isBlockedOrUnresolved(
        accountRef: String?,
        userAccountIdHex: String?,
    ): Boolean = automaticHoldFor(accountRef, userAccountIdHex) != null

    /**
     * Replaces any running mirror with one bound to [accountRef]; a null account only stops the current one. A running
     * mirror of the same account is kept only while [owner], the runtime it reads, is unchanged.
     */
    fun bind(
        accountRef: String?,
        owner: Any? = null,
        open: (accountRef: String) -> BlockListSubscriptionInterface,
    ) {
        if (accountRef == this.accountRef && owner === this.owner && job?.isActive == true) return
        this.owner = owner
        if (accountRef == null) {
            stop()
            return
        }
        job?.cancel()
        job = null
        publish(accountRef = accountRef, users = emptyList(), revision = null, available = true)
        job = scope.launch { receive(accountRef, open) }
    }

    /**
     * Stops the mirror and forgets the bound account's list. Returns the receive job it cancelled, if any,
     * so a caller that must not outlive it (a test tearing down its main dispatcher) can wait for it.
     */
    fun stop(): Job? {
        val stopped = job
        stopped?.cancel()
        job = null
        publish(accountRef = null, users = emptyList(), revision = null, available = true)
        return stopped
    }

    /** Applies one replacement and reports a list that just became usable; MDK's revision is monotonic per account. */
    internal fun install(
        snapshot: BlockListSnapshotFfi,
        accountRef: String? = atomicSnapshot.accountRef,
    ) {
        val current = atomicSnapshot.revision.takeIf { accountRef == atomicSnapshot.accountRef }
        if (current != null && snapshot.revision <= current) return
        val wasReady = current != null && atomicSnapshot.available
        publish(
            accountRef = accountRef,
            users = snapshot.users,
            revision = snapshot.revision,
            available = true,
        )
        if (!wasReady && accountRef != null) onListReady(accountRef)
    }

    /** Marks the list unavailable while keeping the last known users for display. */
    internal fun markUnavailable() {
        val unavailable = atomicSnapshot.copy(available = false)
        atomicSnapshot = unavailable
        Snapshot.withMutableSnapshot { composeSnapshot = unavailable }
    }

    /** Atomically publishes the off-main snapshot before updating Compose-observable state. */
    private fun publish(
        accountRef: String?,
        users: List<BlockedUserFfi>,
        revision: ULong?,
        available: Boolean,
    ) {
        val next =
            BlockListStateSnapshot(
                accountRef = accountRef,
                users = users,
                revision = revision,
                available = available,
                blockedIds = users.mapTo(hashSetOf()) { it.publicKey.lowercase(Locale.ROOT) },
            )
        atomicSnapshot = next
        Snapshot.withMutableSnapshot { composeSnapshot = next }
    }

    /** Mirrors the account's block list until it ends, and shows a failing list as unavailable, not a crash. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun receive(
        accountRef: String,
        open: (String) -> BlockListSubscriptionInterface,
    ) {
        val subscription =
            try {
                // A cancellation as the IO context returns would otherwise drop the opened handle unreleased (#3718).
                openOwnedAcrossDispatch(close = ::closeBlockListSubscription) { deliver ->
                    withContext(Dispatchers.IO) { deliver(open(accountRef)) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                appStateDebug(failure) { "block list subscription unavailable" }
                markUnavailable()
                return
            }
        try {
            withContext(Dispatchers.IO) { subscription.snapshot() }?.let(::install)
            while (currentCoroutineContext().isActive) {
                val next = withContext(Dispatchers.IO) { subscription.next() } ?: break
                install(next)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Throwable) {
            appStateDebug(failure) { "block list mirror ended" }
            markUnavailable()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { closeBlockListSubscription(subscription) } }
        }
    }
}

/** Closes a block-list subscription when its binding is closeable, the production one always is. */
private fun closeBlockListSubscription(subscription: BlockListSubscriptionInterface) {
    (subscription as? AutoCloseable)?.close()
}

/** Opens [accountRef]'s block-list subscription through any test override or live MarmotKit runtime. */
@Suppress("MissingUseCall") // Caller (BlockListMirror.bind) owns closing the returned subscription.
internal fun WhiteNoiseAppState.openBlockListSubscription(accountRef: String): BlockListSubscriptionInterface =
    liveSubscriptionOverrides.blockList?.invoke(accountRef) ?: marmot().subscribeBlockedUsers(accountRef)

/** Whether a live runtime, test override, or active mirror exists so another profile's block state must load. */
internal fun WhiteNoiseAppState.hasBlockListSource(): Boolean {
    val hasProvider = liveSubscriptionOverrides.blockList != null || marmotOrNull() != null
    val hasActiveMirror = runtimeMirrors.blocks.accountRef != null || !runtimeMirrors.blocks.available
    return hasProvider || hasActiveMirror
}

/**
 * Binds the runtime block-list and trusted-fetch mirrors to [accountRef] using the live MarmotKit runtime. Once the
 * list loads, the chat list prepares the stored pictures it had to skip while nobody knew who is blocked (#6081).
 */
internal fun WhiteNoiseAppState.bindBlockListMirror(accountRef: String?) {
    runtimeMirrors.blocks.onListReady = ::warmStoredPicturesOfCurrentChats
    val runtime = captureHostPerformanceRuntimeOwner()?.runtime
    runtimeMirrors.blocks.bind(accountRef, runtime, ::openBlockListSubscription)
    syncTrustedFetchPolicy(accountRef)
}

/**
 * Reopens the block list of chats kept from a runtime that failed to start while no screen showed its error. The
 * list ended with that runtime, while those chats are reused. A list that still runs is left alone.
 */
internal suspend fun WhiteNoiseAppState.resumeBlockListMirror() {
    withContext(Dispatchers.Main.immediate) {
        val kept = runtimeMirrors.blocks.accountRef
        if (kept != null && kept == activeAccountRef) bindBlockListMirror(kept)
    }
}

/**
 * Blocks or unblocks [userAccountIdHex] for [accountRef] and reports how MDK settled it. An uncertain
 * publication is not success: the UI keeps the previous state and offers the same request again. Each
 * typed outcome is returned to the UI; the engine's detail text carries no user-facing value.
 */
@Suppress("SwallowedException")
internal suspend fun WhiteNoiseAppState.setUserBlocked(
    accountRef: String,
    userAccountIdHex: String,
    blocked: Boolean,
): BlockOutcome =
    try {
        marmotIo { if (blocked) blockUser(accountRef, userAccountIdHex) else unblockUser(accountRef, userAccountIdHex) }
        BlockOutcome.Confirmed
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (uncertain: MarmotKitException.BlockPublicationUncertain) {
        BlockOutcome.Uncertain
    } catch (unavailable: MarmotKitException.BlockListUnavailable) {
        BlockOutcome.Unavailable
    } catch (tooLarge: MarmotKitException.EventTooLarge) {
        BlockOutcome.TooLarge
    } catch (failure: MarmotKitException) {
        appStateDebug(failure) { "block state change failed" }
        BlockOutcome.Failed
    } finally {
        retentionWakes.invalidate()
    }

/**
 * Whether the active account blocks [userAccountIdHex], from the live mirror when bound, else from MDK.
 * Null means nobody could answer: the mirror holds no revision yet and the authoritative read failed or the
 * block list is unavailable. Callers must keep the block action disabled instead of reading null as "not
 * blocked", which would offer Block for someone already blocked.
 */
internal suspend fun WhiteNoiseAppState.isUserBlocked(
    accountRef: String,
    userAccountIdHex: String,
): Boolean? =
    resolveBlockedState(runtimeMirrors.blocks, accountRef, userAccountIdHex) {
        marmotIo { isUserBlocked(accountRef, userAccountIdHex) }
    }

/** The mirror's answer when it is bound, available, and has a revision, else [read]'s, or null on failure. */
internal suspend fun resolveBlockedState(
    mirror: BlockListMirror,
    accountRef: String,
    userAccountIdHex: String,
    read: suspend () -> Boolean,
): Boolean? {
    mirror.blockedOrNull(accountRef, userAccountIdHex)?.let { return it }
    return runCatchingCancellable { read() }.getOrNull()
}
