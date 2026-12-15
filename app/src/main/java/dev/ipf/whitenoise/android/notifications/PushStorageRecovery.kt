package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint

/** Presentation of retained push state; none of these values authorizes deleting data or clearing a fence. */
enum class PushStorageRecovery {
    Checking,
    Ready,
    StorageUnavailable,
    LegacyImportPending,
    CleanupReconciliationRequired,
}

internal const val KEY_PENDING_RESTORES = "pending_native_push_restores"
private const val RESTORE_QUEUE_COMMIT_ATTEMPTS = 3

/** Returns accounts whose failed delivery-change rollback must still turn native push off. */
internal fun PushTokenStore.pendingRestores(): Set<String> {
    val stored = preferences.getStringSet(KEY_PENDING_RESTORES, emptySet())
    return stored?.toSet() ?: emptySet()
}

/** Returns every account that must turn native push off before it may register again. */
internal fun PushTokenStore.pendingNativePushOff(): Set<String> = pendingDisables() + pendingRestores()

/**
 * Returns a registration sync's result for [account] when queued work or a disabled flag means it must not
 * register now, or null to go on. A queued disable or rollback skips it, so a stale enabled flag can't
 * re-register it. A queued clear would delete the registration once it drains, so it is retried after the clear.
 */
internal fun PushTokenStore.syncOutcomeBeforeRegistration(
    account: String,
    nativePushEnabled: Boolean,
): Boolean? =
    when {
        account in pendingNativePushOff() || !nativePushEnabled -> true
        account in pendingClears() -> false
        else -> null
    }

/**
 * Durably queues a rollback to native push off that could not reach the account's worker, together with its
 * registration cleanup, in one commit so a restart never keeps one obligation without the other. A failed
 * commit is retried, since it may already have updated the in-memory view.
 */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.recordPendingRestore(account: String): Boolean {
    if (account.isBlank()) return false
    return synchronized(PushTokenStore.LOCK) {
        (1..RESTORE_QUEUE_COMMIT_ATTEMPTS).any {
            // Unreadable storage counts as a failed write, so one account cannot abort the rest of a rollback.
            runCatching {
                preferences
                    .edit()
                    .putStringSet(KEY_PENDING_RESTORES, pendingRestores() + account)
                    .putStringSet(KEY_PENDING_CLEARS, pendingClears() + account)
                    .commit()
            }.getOrDefault(false)
        }
    }
}

/** Drops [account]'s rollback obligation once its native push is off, or keeps it if the write fails. */
@SuppressLint("ApplySharedPref")
internal fun PushTokenStore.clearPendingRestore(account: String): Boolean {
    if (account.isBlank()) return false
    return synchronized(PushTokenStore.LOCK) {
        // Recommit even an in-memory absence, since an earlier failed write may have removed it only in memory.
        val current = runCatching { pendingRestores() }.getOrElse { return@synchronized false }
        val cleared =
            runCatching {
                preferences.edit().putStringSet(KEY_PENDING_RESTORES, current - account).commit()
            }.getOrDefault(false)
        if (!cleared) {
            // A failed commit may already drop the account from memory. Put the obligation back so a later
            // Push choice cannot read that absence as done.
            runCatching { preferences.edit().putStringSet(KEY_PENDING_RESTORES, current).commit() }
        }
        cleared
    }
}

/** True when an explicit registration sync, clear, disable, restore, or storage recovery obligation is persisted. */
internal fun PushTokenStore.hasExplicitPushRegistrationObligation(): Boolean =
    nativePushRegistrationSyncPending() ||
        pendingClears().isNotEmpty() ||
        pendingDisables().isNotEmpty() ||
        pendingRestores().isNotEmpty() ||
        !registrationAllowed()

/** True when legacy push sources are already migrated and absent on disk, avoiding repeated deletes and fsyncs. */
internal fun isPushLegacyImportAlreadyClean(
    appContext: android.content.Context,
    safety: android.content.SharedPreferences,
    dataDirKey: String,
    legacySources: List<String>,
    unconfirmedImports: Set<Pair<String, String>>,
): Boolean =
    !safety.getBoolean("migration_unknown", true) &&
        !safety.getBoolean("quarantine_cleanup_unknown", false) &&
        safety.getStringSet("quarantined_sources", emptySet()).isNullOrEmpty() &&
        legacySources.none { source ->
            (dataDirKey to source) in unconfirmedImports ||
                java.io.File(java.io.File(appContext.dataDir, "shared_prefs"), "$source.xml").exists()
        }

/** Persists legacy import results and returns whether every legacy source is cleanly resolved. */
@SuppressLint("ApplySharedPref")
internal fun commitPushLegacyImportSafety(
    safety: android.content.SharedPreferences,
    pending: Boolean,
    quarantined: Set<String>,
    blocked: Boolean,
): Boolean {
    check(
        safety
            .edit()
            .putBoolean("migration_unknown", pending)
            .putStringSet("quarantined_sources", quarantined)
            .putBoolean("quarantine_cleanup_unknown", blocked)
            .commit(),
    )
    return !pending && !blocked
}

/** Reads the durable push-storage safety flags to classify recovery state. */
internal fun pushStorageRecoveryStatus(safety: android.content.SharedPreferences): PushStorageRecovery =
    when {
        safety.getBoolean("cleanup_unknown", false) ||
            safety.getBoolean("quarantine_cleanup_unknown", false) ->
            PushStorageRecovery.CleanupReconciliationRequired
        safety.getBoolean("migration_unknown", true) -> PushStorageRecovery.LegacyImportPending
        else -> PushStorageRecovery.Ready
    }

/** Runs serialized legacy push import under PushTokenStore.LOCK when migration is needed and unthrottled. */
@Suppress("LongParameterList", "ReturnCount")
internal fun runLegacyPushImportIfNeeded(
    appContext: android.content.Context,
    safety: android.content.SharedPreferences,
    dataDirKey: String,
    nextImportAttemptMs: Long,
    legacySources: List<String>,
    completedImportDirs: MutableSet<String>,
    forceLegacyRetryDirs: MutableSet<String>,
    unconfirmedImports: Set<Pair<String, String>>,
    importSource: (String) -> PushLegacyImportOutcome,
): Long {
    val forced = dataDirKey in forceLegacyRetryDirs
    val unknown = safety.getBoolean("migration_unknown", true)
    val needsImport = forced || dataDirKey !in completedImportDirs || unknown
    if (!needsImport || android.os.SystemClock.elapsedRealtime() < nextImportAttemptMs) return nextImportAttemptMs
    val alreadyClean =
        !forced && isPushLegacyImportAlreadyClean(appContext, safety, dataDirKey, legacySources, unconfirmedImports)
    if (alreadyClean) {
        completedImportDirs += dataDirKey
        return nextImportAttemptMs
    }
    val retainedQuarantine =
        if (!forced && !safety.getBoolean("quarantine_cleanup_unknown", false)) {
            safety.getStringSet("quarantined_sources", emptySet()).orEmpty()
        } else {
            emptySet()
        }
    val results =
        legacySources.associateWith { source ->
            if (source in retainedQuarantine) {
                PushLegacyImportOutcome.QUARANTINED
            } else {
                runCatching { importSource(source) }.getOrDefault(PushLegacyImportOutcome.PENDING)
            }
        }
    val done =
        commitPushLegacyImportSafety(
            safety = safety,
            pending = results.containsValue(PushLegacyImportOutcome.PENDING),
            quarantined = results.filterValues { it.quarantined }.keys,
            blocked = results.containsValue(PushLegacyImportOutcome.BLOCKED),
        )
    forceLegacyRetryDirs -= dataDirKey
    return if (done) {
        completedImportDirs += dataDirKey
        nextImportAttemptMs
    } else {
        android.util.Log.w("PushTokenStorage", "legacy_import_deferred")
        android.os.SystemClock.elapsedRealtime() + LEGACY_IMPORT_DEFER_MS
    }
}

private const val LEGACY_IMPORT_DEFER_MS = 30_000L

internal enum class PushLegacyImportOutcome(
    val quarantined: Boolean = false,
) {
    IMPORTED,
    PENDING,
    QUARANTINED(true),
    BLOCKED(true),
}
