package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.ui.conversation.media.SHARED_MEDIA_MAX_AGE_MS
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
 * cancellation between accounts. Once the sweep's outcomes are applied, even after a failed sweep, the same admitted
 * work clears the account's saved forward if a source deadline has passed (#6383), since the pruned rows may leave no
 * deadline to run another sweep.
 */
internal suspend fun WhiteNoiseAppState.runAdmittedRetentionSweep(
    accountRef: String,
    nowMillis: Long,
) {
    withContext(NonCancellable) {
        runRetentionSweep(accountRef, nowMillis)
        retireExpiredPendingForward(accountRef, nowMillis)
    }
}

/**
 * Run the engine-owned retention sweep for one account and apply the
 * Android-owned consequences for every pruned group. A group matching
 * [handledGroupIdHex] is skipped and its outcome returned instead, so an
 * open conversation's controller can process its own group against the
 * loaded timeline's precise cache keys. Returns null when the sweep
 * failed or no group matched [handledGroupIdHex].
 */
internal suspend fun WhiteNoiseAppState.runRetentionSweep(
    accountRef: String,
    nowMillis: Long,
    handledGroupIdHex: String? = null,
    onHandledMediaEviction: (suspend (RetentionSweepGroupOutcomeFfi) -> Unit)? = null,
): RetentionSweepGroupOutcomeFfi? {
    val shareBackBlock = DeletedMessageCleanups.Cleanup()
    return try {
        val report =
            runCatchingCancellable {
                val sweep =
                    runCatchingCancellable {
                        marmotIo {
                            // Expired attachments are refused from here on, even while the caller's thread is busy.
                            try {
                                sweepExpiredRetention(accountRef, nowMillis.toULong())
                            } finally {
                                shareBackBlock.begin()
                            }
                        }
                    }
                withContext(NonCancellable) { requestAttachmentRemovalDrain(accountRef) }
                sweep.getOrThrow()
            }.onFailure {
                retentionWakes.pruneFailed(accountRef)
                appStateDebug(it) { "retention sweep failed acct=${accountRef.take(8)}: ${it.readableMessage()}" }
            }.getOrNull()
                ?: return null
        if (report.groups.any { it.status == RetentionSweepStatusFfi.FAILED }) retentionWakes.pruneFailed(accountRef)
        retentionWakes.invalidate()
        applyRetentionSweepOutcomes(accountRef, report.groups, handledGroupIdHex, onHandledMediaEviction) {
            shareBackBlock.end()
        }
    } finally {
        shareBackBlock.end()
    }
}

/**
 * Clears [accountRef]'s saved forward once a saved source deadline passes, and logs a failure for the next sweep. It
 * waits on the forward store, so each sweep calls it only after applying its own outcomes, which a busy store then
 * cannot hold back (#6383).
 */
internal suspend fun WhiteNoiseAppState.retireExpiredPendingForward(
    accountRef: String,
    nowMillis: Long,
) {
    val nowSeconds = (nowMillis.coerceAtLeast(0L) / MILLIS_PER_SECOND).toULong()
    runCatchingCancellable { forwardRequestPersistence.removeExpired(accountRef, nowSeconds) }.onFailure {
        appStateDebug(it) { "expired forward cleanup failed acct=${accountRef.take(RETENTION_LOG_GROUP_LENGTH)}" }
    }
}

/**
 * Clears [accountRef]'s saved forward past its source deadline on the app's own scope (#6383). An open chat's sweep
 * calls it once its visible cleanup is done, so the chat can publish its timeline, or close, without waiting on the
 * forward store, and the cleanup still runs after the chat is gone.
 */
internal fun WhiteNoiseAppState.launchExpiredForwardRetirement(
    accountRef: String,
    nowMillis: Long,
) {
    mutationsScope.launch { retireExpiredPendingForward(accountRef, nowMillis) }
}

/**
 * Applies the Android-owned consequences of every group MDK pruned, skipping and returning [handledGroupIdHex]'s
 * outcome. Evicts expired media caches across every pruned group (including [onHandledMediaEviction]) before
 * awaiting any notification reconciliation, so a busy chat's notification retries never leave another chat's
 * decrypted copies on disk (#674). Calls [onMediaEvicted] between the two, when every expired copy and link is gone.
 */
internal suspend fun WhiteNoiseAppState.applyRetentionSweepOutcomes(
    accountRef: String,
    groups: List<RetentionSweepGroupOutcomeFfi>,
    handledGroupIdHex: String?,
    onHandledMediaEviction: (suspend (RetentionSweepGroupOutcomeFfi) -> Unit)? = null,
    onMediaEvicted: () -> Unit = {},
): RetentionSweepGroupOutcomeFfi? =
    withContext(NonCancellable) {
        // Before any cleanup suspends, so a waiting notification cannot post a pruned message's text meanwhile.
        if (groups.any { it.prunedMessages > 0uL }) notificationContentInvalidations.markPruned(accountRef)
        var handledOutcome: RetentionSweepGroupOutcomeFfi? = null
        val pendingNotifications =
            groups.mapNotNull { outcome ->
                val isHandled =
                    handledGroupIdHex != null && outcome.groupIdHex.equals(handledGroupIdHex, ignoreCase = true)
                if (!isHandled && outcome.prunedMessages > 0uL) {
                    localNotificationPresenter.retirement
                        .captureConversationDismissal(accountRef, outcome.groupIdHex, endsWaits = false)
                } else {
                    null
                }
            }
        try {
            var firstFailure: Throwable? = null
            withShareBacksRefused {
                for (outcome in groups) {
                    if (outcome.status != RetentionSweepStatusFfi.PRUNED &&
                        outcome.status != RetentionSweepStatusFfi.NO_EXPIRED_MESSAGES
                    ) {
                        appStateDebug {
                            val kind = outcome.failureKind?.let { " kind=$it" }.orEmpty()
                            val group = outcome.groupIdHex.take(RETENTION_LOG_GROUP_LENGTH)
                            "retention sweep ${outcome.status} group=$group$kind"
                        }
                    }
                    // MDK reports a prune once, so a group whose cleanup fails must not keep the others from theirs.
                    runCatchingCancellable {
                        if (outcome.groupIdHex.equals(handledGroupIdHex, ignoreCase = true)) {
                            handledOutcome = outcome
                            onHandledMediaEviction?.invoke(outcome)
                        } else {
                            evictExpiredRetentionMedia(accountRef, outcome)
                        }
                    }.onFailure { failure -> firstFailure = firstFailure ?: failure }
                }
            }
            onMediaEvicted()
            firstFailure?.let { throw it }
        } finally {
            withContext(NonCancellable) {
                pendingNotifications.forEach { removePrunedNotificationContent(it) }
            }
        }
        handledOutcome
    }

/**
 * Evicts the media caches of one swept group's pruned rows: the group's in-memory slice, disk entries and playback
 * copies by ciphertext hash.
 */
private suspend fun WhiteNoiseAppState.evictExpiredRetentionMedia(
    accountRef: String,
    outcome: RetentionSweepGroupOutcomeFfi,
) {
    val expiredCiphertextSha256 = outcome.mediaCiphertextSha256.toSet()
    if (expiredCiphertextSha256.isNotEmpty()) {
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
}
