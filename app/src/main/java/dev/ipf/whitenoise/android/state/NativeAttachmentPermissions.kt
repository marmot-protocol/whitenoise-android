package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentAutomaticPermissionFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Orders host events and prevents an obsolete evaluation from restoring automatic permission. */
internal class NativeAttachmentPermissions {
    private val revision = AtomicLong()
    private val runtimeOwner = AtomicReference<Any?>()
    internal val updates = Mutex()
    private val applied = MutableStateFlow(AppliedPermissions(revision = 0L, accounts = emptyMap()))

    /** The revision whose refresh is still applying, or 0 when none is. */
    private val inFlight = AtomicLong()

    /** The permission the native runtime holds for each account under one host revision. */
    internal data class AppliedPermissions(
        val revision: Long,
        val accounts: Map<String, AttachmentAutomaticPermissionFfi>,
    )

    internal val appliedSnapshot: StateFlow<AppliedPermissions>
        get() = applied

    /** Network callback equivalence is scoped to one runtime, revision and signed-in account set. */
    private data class NetworkRefresh(
        val snapshot: AttachmentPermissionNetworkSnapshot,
        val accounts: Set<String>,
        val revision: Long,
        val owner: Any,
    )

    private var networkRefresh: NetworkRefresh? = null

    /**
     * Only network callbacks may reuse an equivalent successful or still-applying refresh. Generic invalidation
     * clears this record, so settings, account and runtime changes always evaluate again. Call under the host's
     * permission refresh lock, like generic invalidate/beginRefresh.
     */
    @Synchronized
    fun beginNetworkRefresh(
        snapshot: AttachmentPermissionNetworkSnapshot,
        accounts: Set<String>,
        owner: Any,
    ): Long? {
        val detachedSnapshot =
            snapshot.copy(
                validatedNetworkHandles = snapshot.validatedNetworkHandles.toSet(),
                networkTypes = snapshot.networkTypes.toSet(),
            )
        val previous = networkRefresh
        if (previous != null) {
            val matchingInputs = previous.snapshot == detachedSnapshot && previous.accounts == accounts
            val matchingOwner = previous.owner === owner && isCurrent(previous.revision, owner)
            if (matchingInputs && matchingOwner) {
                val current = applied.value
                if (refreshInFlight(owner) ||
                    (current.revision == previous.revision && accounts.all { it in current.accounts })
                ) {
                    return null
                }
            }
        }
        val next = invalidate(owner)
        networkRefresh = NetworkRefresh(detachedSnapshot, accounts.toSet(), next, owner)
        beginRefresh(next)
        return next
    }

    /**
     * A network refresh evaluates live inputs after pending preference commits. If any account evaluated a
     * different tuple than its initial key, that revision must never be reused as equivalent to the key again.
     * Clearing, rather than rebinding, also handles A -> B -> A while the coalescer is awaiting this apply.
     */
    @Synchronized
    fun noteNetworkEvaluation(
        expectedRevision: Long,
        expectedOwner: Any,
        snapshot: AttachmentPermissionNetworkSnapshot,
    ) {
        val recorded = networkRefresh ?: return
        if (recorded.revision == expectedRevision &&
            recorded.owner === expectedOwner &&
            recorded.snapshot != snapshot
        ) {
            networkRefresh = null
        }
    }

    /**
     * Invalidates pending evaluations and binds the next revision to one runtime identity. No account counts as
     * applied again until an update under the new revision applies it.
     */
    @Synchronized
    fun invalidate(owner: Any?): Long {
        networkRefresh = null
        runtimeOwner.set(owner)
        val next = revision.incrementAndGet()
        applied.update { current -> if (next > current.revision) AppliedPermissions(next, emptyMap()) else current }
        return next
    }

    /**
     * Suspends until the native runtime holds a permission for [account], under the latest host revision, that
     * [allows] accepts, and returns that revision. A worker that starts in a fresh process, or just after a
     * network change revoked the old approval, would otherwise ask before the approval exists and be refused as
     * policy-blocked. Host inputs can also change before their refresh runs, leaving the previous revision's
     * denial applied, so automatic work waits for an approval that allows its own type.
     */
    suspend fun awaitApplied(
        account: String,
        allows: (AttachmentAutomaticPermissionFfi) -> Boolean = { true },
    ): Long = applied.first { it.accounts[account]?.let(allows) == true }.revision

    /** The host revision whose approval the native runtime holds for [account] now, or null while none is applied. */
    fun appliedRevision(account: String): Long? = applied.value.takeIf { account in it.accounts }?.revision

    /** How many callers are waiting in [awaitApplied], so a test can act exactly while work is held. */
    internal val waitersForTest: StateFlow<Int>
        get() = applied.subscriptionCount

    /** Marks [revision]'s refresh as applying, so a settle timeout does not supersede it with a new one. */
    fun beginRefresh(revision: Long) = inFlight.set(revision)

    /** Clears [revision]'s in-flight mark once its refresh has finished, applied or not. */
    fun endRefresh(revision: Long) {
        inFlight.compareAndSet(revision, 0L)
    }

    /**
     * Whether a refresh under the latest revision for [owner] is still applying. A settle timeout then waits for it
     * instead of starting a new generation, which would revoke and supersede the one about to land.
     */
    fun refreshInFlight(owner: Any?): Boolean {
        val pending = inFlight.get()
        return pending != 0L && pending == revision.get() && runtimeOwner.get() === owner
    }

    /** Whether a retry still belongs to both the latest host inputs and native runtime. */
    fun isCurrent(
        expectedRevision: Long,
        expectedOwner: Any,
    ): Boolean = revision.get() == expectedRevision && runtimeOwner.get() === expectedOwner

    /**
     * Revokes before evaluating. Each native generation is consumed at most once;
     * a stale response is never retried with a freshly minted generation.
     */
    @Suppress("TooGenericExceptionCaught") // Isolate failures so one account cannot strand every other account revoked.
    suspend fun update(
        expectedRevision: Long,
        expectedOwner: Any,
        engine: MarmotInterface,
        accounts: List<String>,
        evaluate: suspend (String) -> NativeFetchPlan,
    ): Set<String> =
        updates.withLock {
            val failed = mutableSetOf<String>()
            for (account in accounts.distinct()) {
                if (!isCurrent(expectedRevision, expectedOwner)) return@withLock failed
                try {
                    val generation = engine.beginNetworkClassUpdate(account)
                    val plan = evaluate(account)
                    if (!isCurrent(expectedRevision, expectedOwner)) return@withLock failed
                    plan.prepare(engine, account)
                    // Native policy I/O can outlive a network switch queued behind this refresh.
                    val unchanged = isCurrent(expectedRevision, expectedOwner) && plan == evaluate(account)
                    if (unchanged &&
                        isCurrent(expectedRevision, expectedOwner) &&
                        engine.setRuntimeNetworkClass(account, generation, plan.network)
                    ) {
                        markApplied(expectedRevision, account, plan.permission)
                    } else {
                        failed += account
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (
                    @Suppress("SwallowedException") error: Exception,
                ) {
                    failed += account
                }
            }
            failed
        }

    /** Records [account]'s applied [permission] only while [appliedRevision] is still the latest host revision. */
    private fun markApplied(
        appliedRevision: Long,
        account: String,
        permission: AttachmentAutomaticPermissionFfi,
    ) {
        applied.update { current ->
            if (current.revision == appliedRevision) {
                current.copy(accounts = current.accounts + (account to permission))
            } else {
                current
            }
        }
    }
}

/** Snapshot of the applied native automatic permission for one account under one host revision. */
internal data class AppliedAccountPermission(
    val revision: Long,
    val permission: AttachmentAutomaticPermissionFfi?,
) {
    /** True when the native runtime currently holds an applied permission allowing [type]. */
    fun allows(type: MediaAutoDownloadType): Boolean = permission?.allows(type) == true
}

/** Current applied permission snapshot for [account], with null permission while revoked or not yet applied. */
internal fun NativeAttachmentPermissions.appliedState(account: String): AppliedAccountPermission {
    val current = appliedSnapshot.value
    return AppliedAccountPermission(current.revision, current.accounts[account])
}

/** Reactive stream of applied permission revisions and values for [account]. */
internal fun NativeAttachmentPermissions.appliedStateFlow(account: String): Flow<AppliedAccountPermission> =
    appliedSnapshot
        .map { AppliedAccountPermission(it.revision, it.accounts[account]) }
        .distinctUntilChanged()

/** Serializes direct durable fetch-policy writes against network-class category refreshes. */
internal suspend fun <T> NativeAttachmentPermissions.lockPolicy(run: suspend () -> T): T = updates.withLock { run() }

/** Whether this applied permission lets MDK fetch [type] automatically. */
internal fun AttachmentAutomaticPermissionFfi.allows(type: MediaAutoDownloadType): Boolean =
    when (type) {
        MediaAutoDownloadType.Image -> images
        MediaAutoDownloadType.Video -> videos
        MediaAutoDownloadType.Audio -> audio
        MediaAutoDownloadType.Document -> files
    }

/** Denies unvalidated connections, system savers, and paused accounts before applying the network matrix. */
internal fun MediaAutoDownloadMatrix.nativePermission(
    networkTypes: Set<MediaAutoDownloadNetwork>,
    validated: Boolean,
    paused: Boolean,
    systemSaverRestricted: Boolean = false,
): AttachmentAutomaticPermissionFfi {
    fun allowed(type: MediaAutoDownloadType): Boolean {
        if (!validated || paused || systemSaverRestricted) return false
        return shouldAutoDownload(type, networkTypes)
    }
    return AttachmentAutomaticPermissionFfi(
        images = allowed(MediaAutoDownloadType.Image),
        videos = allowed(MediaAutoDownloadType.Video),
        audio = allowed(MediaAutoDownloadType.Audio),
        files = allowed(MediaAutoDownloadType.Document),
    )
}

/** Immutable platform inputs, including identity changes that leave the category mask unchanged. */
internal data class AttachmentPermissionNetworkSnapshot(
    val defaultNetworkHandle: Long?,
    val validatedNetworkHandles: Set<Long>,
    val hasActiveNetwork: Boolean,
    val hasValidatedInternet: Boolean,
    val networkTypes: Set<MediaAutoDownloadNetwork>,
    val systemSaverRestricted: Boolean = false,
)
