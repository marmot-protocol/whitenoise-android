package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** MDK's always-on key-reveal security record shares the audit directory and is never part of a decline. */
internal const val KEY_REVEAL_AUDIT_FILE = "audit-key-reveal.jsonl"

/** The deferred diagnostics question of this install. */
internal val WhiteNoiseAppState.diagnosticsInvitation: DiagnosticsInvitation
    get() = auditUploadConsent.invitation

/**
 * Deletes the diagnostic logs kept before an answer. The recorder is already off, so no new file appears; the
 * key-reveal record is kept. Any failed deletion throws, leaving the deletion pending for the next start.
 */
internal suspend fun MarmotInterface.deleteUnsharedAuditLogs() {
    var failure: Throwable? = null
    auditLogFiles()
        .filter { it.fileName != KEY_REVEAL_AUDIT_FILE }
        .forEach { file ->
            runCatchingCancellable { deleteAuditLogFile(file.path) }.exceptionOrNull()?.let { failure = failure ?: it }
        }
    failure?.let { throw it }
}

/** Finishes audit setup after native startup: deletes logs left by an earlier decline or expiry. */
internal suspend fun WhiteNoiseAppState.afterAuditRuntimeStart(runtime: MarmotInterface) {
    auditLogSettingsMutex.withLock { auditUploadConsent.purgeUnsharedLogs { runtime.deleteUnsharedAuditLogs() } }
    watchDiagnosticsRecordingExpiry()
}

/**
 * Ends unanswered recording when its window passes while this process runs. The window is wall-clock time, so the
 * watch rechecks at least every minute instead of sleeping until the deadline, which would stretch in deep sleep.
 * Idempotent; called whenever recording may have started.
 */
internal fun WhiteNoiseAppState.watchDiagnosticsRecordingExpiry() {
    val invitation = diagnosticsInvitation
    if (!invitation.recording || invitation.expiryWatch?.isActive == true) return
    invitation.expiryWatch =
        notificationScope.launch {
            while (invitation.recording) {
                if (invitation.recordingDue()) expireUnansweredDiagnosticsRecording()
                val remaining = invitation.recordingRemainingMs() ?: break
                // A failed expiry leaves the window overdue; retry after a full interval.
                val interval = DIAGNOSTICS_INVITATION_EXPIRY_CHECK_MS
                delay(remaining.takeIf { it > 0L }?.coerceAtMost(interval) ?: interval)
            }
        }
}

/** Stops unanswered recording at the end of its window and deletes what it kept. */
internal suspend fun WhiteNoiseAppState.expireUnansweredDiagnosticsRecording() {
    runCatchingCancellable {
        marmotIo {
            val runtime = this
            auditLogSettingsMutex.withLock {
                // Settings already presents unshared recording as off, so only the files change.
                if (auditUploadConsent.expireUnansweredRecording(runtime)) {
                    auditUploadConsent.purgeUnsharedLogs { runtime.deleteUnsharedAuditLogs() }
                }
            }
        }
    }.onFailure { appStateDebug { "diagnostics invitation expiry failed: ${it.readableMessage()}" } }
}

/**
 * Not now on the chat-list card: declines both choices that are still open, which stops recording and deletes
 * the logs kept so far. Usage analytics was never collected, so only its decline is saved.
 */
internal suspend fun WhiteNoiseAppState.declineDiagnosticsInvitation(): Boolean {
    val logsDeclined = !diagnosticsInvitation.pending || setAuditLogsEnabled(false)
    val usageDeclined = !logsDeclined || !diagnostics.requiresChoice || setTelemetryEnabled(false)
    return logsDeclined && usageDeclined
}
