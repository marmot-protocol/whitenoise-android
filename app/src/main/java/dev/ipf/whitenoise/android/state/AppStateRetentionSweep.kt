package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.ui.conversation.media.SHARED_MEDIA_MAX_AGE_MS
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val RETENTION_LOG_GROUP_LENGTH = 8
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Sweeps closed conversations across signed-in accounts (#745) when a deadline falls due.
 * Expired messages, decrypted L2 media, and stale tray cards are removed without reopening a
 * conversation; [ConversationController.start] handles the open-conversation path.
 *
 * One engine-owned `sweepExpiredRetention` call per account atomically applies clock-skew,
 * unread-anchor, and scan-cap deferrals on its serialized command worker. Android handles
 * tray-card dismissal (#333) and decrypted media-cache eviction (#334) per pruned group.
 *
 * Failures are isolated per account and logged; cancellation propagates. The worker checks
 * MDK's account inventory before starting the notification runtime, and eligible accounts
 * can still bootstrap after process death without a UI.
 */
suspend fun WhiteNoiseAppState.sweepExpiredDisappearingMessages() {
    ensureNotificationRuntimeStarted()
    if (retentionSweepRuntimeOrNull() == null) return
    val signedInAccounts = accounts.filter { it.isSignedInSigningAccount() && accountSetup.eligible(it) }
    for (account in signedInAccounts) {
        currentCoroutineContext().ensureActive()
        runAdmittedRetentionSweep(account.label, System.currentTimeMillis())
    }
    scheduleDisplayThumbnailReconciliation().join()
    withContext(Dispatchers.IO) { sweepAgedSharedMedia(appContext, SHARED_MEDIA_MAX_AGE_MS) }
}

/**
 * One account's background sweep, run to completion once it is admitted. MDK reports a committed prune only once, so
 * a cancellation between that commit and its report (a schedule cancelled by an unlink, say) would discard the only
 * list of what to evict and leave the pruned messages' decrypted copies on disk. The caller still checks for
 * cancellation between accounts.
 */
internal suspend fun WhiteNoiseAppState.runAdmittedRetentionSweep(
    accountRef: String,
    nowMillis: Long,
) {
    withContext(NonCancellable) { runRetentionSweep(accountRef, nowMillis) }
}

/**
 * Run the engine-owned retention sweep for one account and apply the
 * Android-owned consequences for every pruned group. A group matching
 * [handledGroupIdHex] is skipped and its outcome returned instead, so an
 * open conversation's controller can process its own group against the
 * loaded timeline's precise cache keys. Returns null when the sweep
 * failed or no group matched [handledGroupIdHex]. After the engine
 * sweep, even a failed one, and after its outcomes are applied, it also
 * clears the account's saved forward once a source deadline has passed
 * (#6383).
 */
internal suspend fun WhiteNoiseAppState.runRetentionSweep(
    accountRef: String,
    nowMillis: Long,
    handledGroupIdHex: String? = null,
): RetentionSweepGroupOutcomeFfi? {
    val report =
        runCatchingCancellable {
            try {
                marmotIo { sweepExpiredRetention(accountRef, nowMillis.toULong()) }
            } finally {
                withContext(NonCancellable) { requestAttachmentRemovalDrain(accountRef) }
            }
        }.onFailure {
            retentionWakes.pruneFailed(accountRef)
            appStateDebug(it) { "retention sweep failed acct=${accountRef.take(8)}: ${it.readableMessage()}" }
        }.getOrNull()
    // The forward cleanup waits on the store lane, so it runs after the prune's notification fence, never before it.
    if (report == null) {
        retireExpiredPendingForward(accountRef, nowMillis)
        return null
    }
    if (report.groups.any { it.status == RetentionSweepStatusFfi.FAILED }) retentionWakes.pruneFailed(accountRef)
    retentionWakes.invalidate()
    return applyRetentionSweepOutcomes(accountRef, report.groups, handledGroupIdHex)
        .also { retireExpiredPendingForward(accountRef, nowMillis) }
}

/** Clears [accountRef]'s saved forward once a saved source deadline passes, and logs a failure for the next sweep. */
private suspend fun WhiteNoiseAppState.retireExpiredPendingForward(
    accountRef: String,
    nowMillis: Long,
) {
    val nowSeconds = (nowMillis.coerceAtLeast(0L) / MILLIS_PER_SECOND).toULong()
    runCatchingCancellable { forwardRequestPersistence.removeExpired(accountRef, nowSeconds) }.onFailure {
        appStateDebug(it) { "expired forward cleanup failed acct=${accountRef.take(RETENTION_LOG_GROUP_LENGTH)}" }
    }
}

/**
 * Applies the Android-owned consequences of every group MDK pruned, skipping and returning [handledGroupIdHex]'s
 * outcome. MDK has already deleted these rows and never reports them again, so the cleanup runs to completion even
 * if the sweep is cancelled meanwhile; otherwise decrypted copies of pruned messages could stay on disk (#674).
 */
internal suspend fun WhiteNoiseAppState.applyRetentionSweepOutcomes(
    accountRef: String,
    groups: List<RetentionSweepGroupOutcomeFfi>,
    handledGroupIdHex: String?,
): RetentionSweepGroupOutcomeFfi? =
    withContext(NonCancellable) {
        // Before any cleanup suspends, so a waiting notification cannot post a pruned message's text meanwhile.
        if (groups.any { it.prunedMessages > 0uL }) notificationContentInvalidations.markPruned(accountRef)
        var handledOutcome: RetentionSweepGroupOutcomeFfi? = null
        for (outcome in groups) {
            // Keep the old per-group signal: a persistently deferring or
            // failing group must not be silent just because the account call
            // succeeded.
            if (outcome.status != RetentionSweepStatusFfi.PRUNED &&
                outcome.status != RetentionSweepStatusFfi.NO_EXPIRED_MESSAGES
            ) {
                appStateDebug {
                    val kind = outcome.failureKind?.let { " kind=$it" }.orEmpty()
                    val group = outcome.groupIdHex.take(RETENTION_LOG_GROUP_LENGTH)
                    "retention sweep ${outcome.status} group=$group$kind"
                }
            }
            // Case-insensitive like every other hex-id comparison here: a
            // casing drift must not reroute the open group to the fail-closed
            // whole-slice path.
            if (handledGroupIdHex != null && outcome.groupIdHex.equals(handledGroupIdHex, ignoreCase = true)) {
                handledOutcome = outcome
            } else {
                processRetentionSweepOutcome(accountRef, outcome)
            }
        }
        handledOutcome
    }

/**
 * Evicts the media caches of one swept group's pruned rows: the group's in-memory slice, disk entries and playback
 * copies by ciphertext hash, and dismisses its notifications. Groups the open conversation already handled skip it.
 */
private suspend fun WhiteNoiseAppState.processRetentionSweepOutcome(
    accountRef: String,
    outcome: RetentionSweepGroupOutcomeFfi,
) {
    // When the engine actually pruned rows, clear the conversation's tray
    // card so it can't keep pointing at a now-vanished message.
    if (outcome.prunedMessages > 0uL) {
        localNotificationPresenter.retirement
            .captureConversationDismissal(accountRef, outcome.groupIdHex, endsWaits = false)
            ?.let { dismissPrunedConversationCards(it) }
    }
    val expiredCiphertextSha256 = outcome.mediaCiphertextSha256.toSet()
    if (expiredCiphertextSha256.isEmpty()) return
    // The engine ran gate and prune atomically, so no pre-prune media rows
    // exist to map ciphertext tags to exact cache keys. Fail closed for
    // the in-memory tier: drop the group's whole L1 slice — decrypted
    // bytes must not outlive the retention window, and a closed
    // conversation re-hydrates lazily from disk. The disk tier evicts
    // precisely by its persisted ciphertext tag, independent of load
    // state.
    withContext(Dispatchers.Main.immediate) {
        mediaMemoryCacheKeysSnapshot()
            .filter { mediaCacheKeyInGroup(it, accountRef, outcome.groupIdHex) }
            .forEach(::removeMediaMemoryCacheEntry)
    }
    withContext(Dispatchers.IO) {
        removeMediaDiskCacheTags(expiredCiphertextSha256)
    }
    // Playback copies carry their ciphertext hash, so exactly the expired attachments' copies go, in any group.
    purgeRemovedMessagePlayback(accountRef, outcome.groupIdHex, emptySet(), expiredCiphertextSha256)
}
