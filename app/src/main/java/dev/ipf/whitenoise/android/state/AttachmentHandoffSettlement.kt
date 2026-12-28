package dev.ipf.whitenoise.android.state

import android.net.Uri
import android.util.Log
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

private const val HANDOFF_LOG_TAG = "AttachmentHandoff"

/**
 * Owns cancellation-shielded URI grant revocations, native lease releases, in-flight async release tracking,
 * and message/account-scoped retry queues for [AttachmentHandoffCoordinator].
 */
internal class AttachmentHandoffSettlement(
    private val stateLock: Any,
    private val gateway: AttachmentHandoffGateway,
    private val revokeGrant: (Uri) -> Unit,
    private val releaseRetryDelaysMs: List<Long>,
    private val ioDispatcher: CoroutineDispatcher,
    private val coordinatorScope: CoroutineScope,
) {
    private val inFlightAsyncReleases = LinkedHashSet<TrackedAsyncRelease>()
    private val pendingRetryReleases = ConcurrentHashMap<String, HandoffReleaseIdentity>()
    private val pendingRetryRevocations = ConcurrentHashMap<Uri, HandoffReleaseIdentity>()

    /** Snapshots in-flight async releases matching [accountFilter] (or all when null) while holding [stateLock]. */
    fun snapshotInFlightReleasesLocked(accountFilter: String? = null): List<TrackedAsyncRelease> =
        if (accountFilter == null) {
            inFlightAsyncReleases.toList()
        } else {
            inFlightAsyncReleases.filter { it.accountRef == accountFilter }
        }

    /** Snapshots in-flight async releases matching removed message IDs or hashes while holding [stateLock]. */
    fun snapshotMatchingInFlightReleasesLocked(
        accountRef: String,
        removedIds: Set<String>,
        removedHashes: Set<String>,
    ): List<TrackedAsyncRelease> =
        inFlightAsyncReleases.filter { release ->
            release.identity.matchesMessage(accountRef, removedIds, removedHashes)
        }

    /** Snapshots in-flight async releases matching ([accountRef], [normalizedGroupId]) while holding [stateLock]. */
    fun snapshotMatchingGroupInFlightReleasesLocked(
        accountRef: String,
        normalizedGroupId: String,
    ): List<TrackedAsyncRelease> =
        inFlightAsyncReleases.filter { release ->
            release.identity.matchesGroup(accountRef, normalizedGroupId)
        }

    /** Updates message identity tags on in-flight releases and pending retry queues while holding [stateLock]. */
    fun rebindInFlightReleasesLocked(
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ) {
        inFlightAsyncReleases.forEach { release ->
            release.identity.reboundOrNull(tempKey, confirmed, hashes)?.let { release.identity = it }
        }
        pendingRetryReleases.keys.toList().forEach { leaseId ->
            pendingRetryReleases.computeIfPresent(leaseId) { _, id ->
                id.reboundOrNull(tempKey, confirmed, hashes) ?: id
            }
        }
        pendingRetryRevocations.keys.toList().forEach { uri ->
            pendingRetryRevocations.computeIfPresent(uri) { _, id ->
                id.reboundOrNull(tempKey, confirmed, hashes) ?: id
            }
        }
    }

    /** Snapshot of pending retryable release lease IDs for tests. */
    fun pendingReleaseRetries(): Set<String> = pendingRetryReleases.keys.toSet()

    /**
     * Atomically allocates and registers tracked async revocation/release jobs for [entries] while holding
     * [stateLock]; callers must start each returned release's lazy job after releasing [stateLock].
     */
    fun enqueueAsyncReleasesLocked(entries: Iterable<RegisteredAttachmentHandoff>): List<TrackedAsyncRelease> =
        entries.map { entry ->
            val tracked =
                TrackedAsyncRelease(
                    leaseId = entry.leaseId,
                    uri = entry.uri,
                    identity =
                        HandoffReleaseIdentity(
                            accountRef = entry.accountRef,
                            groupIdHex = entry.groupIdHex,
                            attachmentIndex = entry.attachmentIndex,
                            messageIdHex = entry.messageIdHex,
                            sourceMessageIdHex = entry.sourceMessageIdHex,
                            ciphertextSha256 = entry.ciphertextSha256,
                        ),
                )
            val job =
                coordinatorScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    try {
                        withContext(NonCancellable) {
                            revokeGrantTrackingFailure(tracked::identity, entry.uri) { _, failure ->
                                tracked.terminalRevokeFailure = failure
                            }
                            releaseNativeLeaseWithRetry(tracked::identity, entry.leaseId) { _, failure ->
                                tracked.terminalFailure = failure
                            }
                        }
                    } finally {
                        synchronized(stateLock) { inFlightAsyncReleases.remove(tracked) }
                    }
                }
            tracked.job = job
            inFlightAsyncReleases.add(tracked)
            tracked
        }

    /** Joins settling open and async-release jobs, collecting any terminal failures and attempted items. */
    suspend fun joinSettlingWork(
        opens: List<InFlightHandoffControl>,
        releases: List<TrackedAsyncRelease>,
        onFailure: (String, Throwable) -> Unit,
    ): SettlingWorkResult {
        var allSucceeded = true
        val attemptedLeases = HashSet<String>()
        val attemptedUris = HashSet<Uri>()
        opens.forEach { open ->
            open.job?.join()
            open.terminalReleaseFailure?.let { failure ->
                allSucceeded = false
                open.terminalReleaseLeaseId?.let(attemptedLeases::add)
                onFailure("attachment_handoff_release", failure)
            }
        }
        releases.forEach { release ->
            release.job?.join()
            release.terminalRevokeFailure?.let { failure ->
                allSucceeded = false
                attemptedUris += release.uri
                onFailure("attachment_handoff_revoke", failure)
            }
            release.terminalFailure?.let { failure ->
                allSucceeded = false
                attemptedLeases += release.leaseId
                onFailure("attachment_handoff_release", failure)
            }
        }
        return SettlingWorkResult(allSucceeded, attemptedLeases, attemptedUris)
    }

    /** Starts [ownReleases], joins initial & late-swept releases (including concurrent ones), and retries pending. */
    @Suppress("LongParameterList")
    suspend fun finishAwaitedRetirement(
        opens: List<InFlightHandoffControl>,
        existingReleases: List<TrackedAsyncRelease>,
        ownReleases: List<TrackedAsyncRelease>,
        snapshotLateLocked: () -> Pair<List<TrackedAsyncRelease>, List<TrackedAsyncRelease>>,
        matchesPending: (HandoffReleaseIdentity) -> Boolean,
        onFailure: (String, Throwable) -> Unit,
    ): Boolean {
        ownReleases.forEach { it.job?.start() }
        val joined = joinSettlingWork(opens, existingReleases + ownReleases, onFailure)
        val (lateExisting, lateOwn) = synchronized(stateLock) { snapshotLateLocked() }
        lateOwn.forEach { it.job?.start() }
        val lateJoined = joinSettlingWork(emptyList(), lateExisting + lateOwn, onFailure)
        val retriesOk =
            retryPendingCleanupsExcluding(
                skipLeases = joined.attemptedLeases + lateJoined.attemptedLeases,
                skipUris = joined.attemptedUris + lateJoined.attemptedUris,
                onFailure = onFailure,
                matches = matchesPending,
            )
        return joined.allSucceeded && lateJoined.allSucceeded && retriesOk
    }

    /** Retries queued revocations and releases matching [matches], skipping items attempted in this pass. */
    suspend fun retryPendingCleanupsExcluding(
        skipLeases: Set<String>,
        skipUris: Set<Uri>,
        onFailure: (String, Throwable) -> Unit,
        matches: (HandoffReleaseIdentity) -> Boolean,
    ): Boolean {
        var allSucceeded = true
        pendingRetryRevocations.keys.toList().forEach { uri ->
            val identity = pendingRetryRevocations[uri] ?: return@forEach
            if (uri in skipUris || !matches(identity)) return@forEach
            val ok =
                runCatching { revokeGrant(uri) }
                    .onFailure {
                        allSucceeded = false
                        onFailure("attachment_handoff_revoke", it)
                    }.isSuccess
            if (ok) pendingRetryRevocations.remove(uri)
        }
        pendingRetryReleases.keys.toList().forEach { leaseId ->
            val identity = pendingRetryReleases[leaseId] ?: return@forEach
            if (leaseId in skipLeases || !matches(identity)) return@forEach
            if (!releaseNativeLeaseWithRetry({ pendingRetryReleases[leaseId] ?: identity }, leaseId, onFailure)) {
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    /** Revokes [uri]'s read grant, queueing [uri] under its latest identity in memory if revocation fails. */
    fun revokeGrantTrackingFailure(
        identity: () -> HandoffReleaseIdentity,
        uri: Uri,
        onFailure: (String, Throwable) -> Unit = { _, _ -> },
    ): Boolean =
        runCatching { revokeGrant(uri) }
            .onSuccess { pendingRetryRevocations.remove(uri) }
            .onFailure { failure ->
                synchronized(stateLock) { pendingRetryRevocations[uri] = identity() }
                onFailure("attachment_handoff_revoke", failure)
            }.isSuccess

    /** Releases [leaseId] inside [NonCancellable], retrying `Io` failures and queueing unexpected ones. */
    @Suppress("LoopWithTooManyJumpStatements", "TooGenericExceptionCaught")
    suspend fun releaseNativeLeaseWithRetry(
        identity: () -> HandoffReleaseIdentity,
        leaseId: String,
        onFailure: (String, Throwable) -> Unit,
    ): Boolean =
        withContext(NonCancellable + ioDispatcher) {
            var attempt = 0
            var released = false
            while (attempt <= releaseRetryDelaysMs.size) {
                val outcome = runCatchingCancellable { gateway.releaseHandoff(leaseId) }
                if (outcome.isSuccess) {
                    pendingRetryReleases.remove(leaseId)
                    released = true
                    break
                }
                val failure = outcome.exceptionOrNull()!!
                if (isHandoffReleasePermanentFailure(failure)) {
                    pendingRetryReleases.remove(leaseId)
                    Log.w(HANDOFF_LOG_TAG, "handoff_release_permanent_failure")
                    released = true
                    break
                }
                if (!isHandoffReleaseRetryable(failure)) {
                    Log.w(HANDOFF_LOG_TAG, "handoff_release_deferred: ${failure.javaClass.simpleName}")
                    synchronized(stateLock) { pendingRetryReleases[leaseId] = identity() }
                    onFailure("attachment_handoff_release", failure)
                    break
                }
                if (attempt < releaseRetryDelaysMs.size) {
                    delay(releaseRetryDelaysMs[attempt])
                    attempt += 1
                } else {
                    synchronized(stateLock) { pendingRetryReleases[leaseId] = identity() }
                    onFailure("attachment_handoff_release", failure)
                    break
                }
            }
            released
        }
}
