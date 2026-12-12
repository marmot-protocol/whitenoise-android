package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MarmotKitException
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
    val attention: AccountAttentionMirror = AccountAttentionMirror(),
    val blocks: BlockListMirror = BlockListMirror(),
    val teamReporting: TeamReportingMirror = TeamReportingMirror(),
    /** Chats already told a rewind restore failed, per account, so a repeat is not shown twice. Main thread only. */
    val shownRewindRestoreFailures: ShownQueuedRefusals = ShownQueuedRefusals(),
    val messageReports: MessageReportRegistry = MessageReportRegistry(),
) {
    val groupSync = GroupSyncStatus()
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

/**
 * Mirrors one account's live block list. Blocking keeps history and existing DMs, hides blocked authors
 * through MDK's presentation APIs and refuses user-authored sends in those DMs; this mirror only answers
 * "is this account blocked" for the active account and lists blocked users for settings.
 */
internal class BlockListMirror {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /** Account whose list is mirrored, or null when no account is bound. */
    var accountRef: String? by mutableStateOf(null)
        private set

    /** Blocked users of the bound account, in MDK's order; empty until the first replacement arrives. */
    var users: List<BlockedUserFfi> by mutableStateOf(emptyList())
        private set

    /** Revision of the newest installed replacement. */
    var revision: ULong? by mutableStateOf(null)
        private set

    /** False after MDK reported the list unavailable; the UI renders that state instead of "nobody blocked". */
    var available: Boolean by mutableStateOf(true)
        private set

    /** Lower-cased account ids for membership checks. */
    @Volatile
    private var blockedIds: Set<String> = emptySet()

    /** Whether [userAccountIdHex] is blocked by the bound account. */
    fun isBlocked(userAccountIdHex: String): Boolean = userAccountIdHex.lowercase(Locale.ROOT) in blockedIds

    /** [accountRef]'s answer for [userAccountIdHex] once this mirror holds an available list for it, else null. */
    fun blockedOrNull(
        accountRef: String?,
        userAccountIdHex: String?,
    ): Boolean? {
        val bound = available && accountRef != null && accountRef == this.accountRef && revision != null
        return if (bound && userAccountIdHex != null) isBlocked(userAccountIdHex) else null
    }

    /**
     * Classifies [userAccountIdHex]'s live block-list state for [accountRef] into an [AutomaticAttachmentHold],
     * returning [AutomaticAttachmentHold.BlockStateUnavailable] when the mirror is unavailable or unresolved,
     * [AutomaticAttachmentHold.BlockedSender] when [userAccountIdHex] is blocked, or null when permitted.
     * Reads Compose state (`accountRef`, `revision`, `available`) so UI surfaces recompose when state settles.
     */
    fun automaticHoldFor(
        accountRef: String?,
        userAccountIdHex: String?,
    ): AutomaticAttachmentHold? {
        val currentRevision = revision
        val isAvailable = available
        val boundAccount = this.accountRef
        val candidate = userAccountIdHex?.trim()?.takeIf { it.isNotEmpty() }
        val mismatch = boundAccount != null && (accountRef == null || boundAccount != accountRef)
        val pendingSnapshot = boundAccount != null && currentRevision == null
        return when {
            !isAvailable || mismatch || pendingSnapshot -> AutomaticAttachmentHold.BlockStateUnavailable
            candidate != null && isBlocked(candidate) -> AutomaticAttachmentHold.BlockedSender
            else -> null
        }
    }

    /**
     * Whether [userAccountIdHex] should be treated as blocked for [accountRef] from this live mirror alone.
     *
     * Fails closed (`true`) when the mirror is unavailable, or when it is bound to an account without a loaded
     * revision (or bound to a different account), so cold-start and account-switch races never initiate
     * unconsented remote fetches before the authoritative block list lands.
     */
    fun isBlockedOrUnresolved(
        accountRef: String?,
        userAccountIdHex: String?,
    ): Boolean = automaticHoldFor(accountRef, userAccountIdHex) != null

    /** Replaces any running mirror with one bound to [accountRef]; a null account only stops the current one. */
    fun bind(
        accountRef: String?,
        open: (accountRef: String) -> BlockListSubscriptionInterface,
    ) {
        if (accountRef == this.accountRef && job?.isActive == true) return
        stop()
        this.accountRef = accountRef ?: return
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
        accountRef = null
        install(emptyList(), revision = null, available = true)
        return stopped
    }

    /** Applies one replacement; MDK's revision is monotonic per account. */
    internal fun install(snapshot: BlockListSnapshotFfi) {
        val current = revision
        if (current != null && snapshot.revision <= current) return
        install(snapshot.users, snapshot.revision, available = true)
    }

    /** Marks the list unavailable while keeping the last known users for display. */
    internal fun markUnavailable() {
        available = false
    }

    private fun install(
        users: List<BlockedUserFfi>,
        revision: ULong?,
        available: Boolean,
    ) {
        this.users = users
        this.revision = revision
        this.available = available
        blockedIds = users.mapTo(hashSetOf()) { it.publicKey.lowercase(Locale.ROOT) }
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

/** Binds the runtime block-list mirror to [accountRef] using the live MarmotKit subscription. */
internal fun WhiteNoiseAppState.bindBlockListMirror(accountRef: String?) {
    runtimeMirrors.blocks.bind(accountRef) { account -> marmot().subscribeBlockedUsers(account) }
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
