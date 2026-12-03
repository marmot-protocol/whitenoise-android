package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AuditLogSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.marmotkit.UsageDiagnosticsSettingsFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Android disclosure acknowledgement, not a copy of MDK's recording settings or protocol data. */
internal class AuditUploadConsent(
    private val preferences: SharedPreferences,
    val invitation: DiagnosticsInvitation = DiagnosticsInvitation(preferences),
) {
    private val currentDisclosureRevision = 2
    private val revisionKey = "audit_upload_disclosure_revision"
    private val renewalKey = "audit_upload_disclosure_pending"

    val granted: Boolean get() = preferences.getInt(revisionKey, 0) == currentDisclosureRevision
    private val declined: Boolean get() = preferences.getInt(revisionKey, -1) == 0
    var requiresChoice by mutableStateOf(!declined && preferences.getBoolean(renewalKey, false))
        private set
    var startupUploadConfigured = false
        private set
    val readyForStartupMarker: Boolean get() = granted && startupUploadConfigured

    fun choose(enabled: Boolean) {
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)
        val editor =
            preferences
                .edit()
                .putInt(revisionKey, if (enabled) currentDisclosureRevision else 0)
                .putBoolean(renewalKey, false)
        check(invitation.settleInto(editor, shared = enabled).commit()) {
            "Could not save audit upload consent"
        }
        invitation.settled()
        requiresChoice = false
    }

    /** Presents unshared invitation recording as off: only an acknowledged recorder is a sharing choice. */
    fun presented(settings: AuditLogSettingsFfi): AuditLogSettingsFfi {
        val hidden = invitation.recording && !granted
        return if (hidden) settings.copy(enabled = false) else settings
    }

    /** Deletes logs kept before a decline or expiry; a failure keeps the mark so the next start retries. */
    @Suppress("TooGenericExceptionCaught") // A failed deletion is retried later and must not fail the choice.
    suspend fun purgeUnsharedLogs(purge: suspend () -> Unit) {
        if (!invitation.purgePending) return
        try {
            purge()
            invitation.purged()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val detail = failure.takeIf { BuildConfig.DEBUG }
            Log.w("WhiteNoiseAudit", "Could not delete unshared diagnostic logs; retrying at next start", detail)
        }
    }

    /**
     * Ends unanswered recording once its window has passed and stops the recorder. The caller serializes this with
     * other recorder updates and deletes the logs afterwards.
     */
    suspend fun expireUnansweredRecording(runtime: MarmotInterface): Boolean {
        if (!invitation.recordingDue()) return false
        invitation.expire()
        val settings = runtime.auditLogSettings()
        if (settings.enabled && !granted) runtime.setAuditLogSettings(settings.copy(enabled = false))
        return true
    }

    /**
     * The caller serializes this with startup and other settings updates.
     * Clear authorization before changing either durable store. A failed clear
     * leaves the existing receipt untouched and is reported as a failed action.
     */
    @Suppress("TooGenericExceptionCaught") // All native/storage/cancellation failures need cleanup before rethrow.
    suspend fun applyChoice(
        settings: AuditLogSettingsFfi,
        configureUpload: suspend (Boolean) -> Unit,
        persistSettings: suspend (AuditLogSettingsFfi) -> AuditLogSettingsFfi,
        purgeLogs: suspend () -> Unit = {},
    ): AuditLogSettingsFfi {
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)
        configureUpload(false)
        if (!settings.enabled) {
            // Denial survives recorder-cleanup failure; startup cannot restore the token.
            try {
                choose(false)
            } catch (failure: Exception) {
                // If the receipt store fails, persist the stopped recorder so a
                // later process cannot upload using the old acknowledgement.
                withContext(NonCancellable) {
                    runCatching { persistSettings(settings) }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                throw failure
            }
            return persistSettings(settings).also { purgeUnsharedLogs(purgeLogs) }
        }
        // Logs from an ended or declined unanswered window are deleted before a grant can share them. An expiry
        // stops the recorder first, so a failed deletion cannot leave unanswered recording running.
        if (invitation.recordingDue()) {
            invitation.expire()
            persistSettings(settings.copy(enabled = false))
        }
        if (invitation.purgePending) {
            purgeLogs()
            invitation.purged()
        }
        // Recording is configured without upload authorization. A failed recorder
        // write or receipt write cannot authorize a fresh grant.
        return try {
            val stored = persistSettings(settings)
            choose(true)
            configureUpload(true)
            DictationDiagnostics.setEnabled(stored.enabled && granted)
            DmCreationDiagnostics.setEnabled(stored.enabled && granted)
            stored
        } catch (failure: Exception) {
            // No failed grant should be retried as an accepted choice on startup.
            // Keep cleanup alive if the UI coroutine was cancelled at the FFI boundary.
            withContext(NonCancellable) {
                runCatching { configureUpload(false) }.exceptionOrNull()?.let(failure::addSuppressed)
                runCatching { choose(false) }.exceptionOrNull()?.let(failure::addSuppressed)
                runCatching { persistSettings(settings.copy(enabled = false)) }
                    .exceptionOrNull()
                    ?.let(failure::addSuppressed)
            }
            throw failure
        }
    }

    /**
     * Runs before native startup, including background startup.
     * An old local-log choice cannot authorize uploads.
     */
    suspend fun prepare(runtime: MarmotInterface) {
        DictationDiagnostics.setEnabled(false)
        DmCreationDiagnostics.setEnabled(false)
        startupUploadConfigured = false
        runtime.configureAuditRuntime(uploadConsentGranted = false)
        val acknowledged = granted
        // An unreadable recorder may still need to be stopped before an unacknowledged runtime starts.
        val settings =
            if (acknowledged) {
                runCatchingCancellable { runtime.auditLogSettings() }.getOrNull() ?: return
            } else {
                runtime.auditLogSettings()
            }
        if (!acknowledged && prepareInvitation(runtime, settings)) return
        if (settings.enabled && !acknowledged) {
            if (!declined) {
                check(preferences.edit().putBoolean(renewalKey, true).commit()) {
                    "Could not save audit disclosure renewal"
                }
                requiresChoice = true
            }
            runtime.setAuditLogSettings(settings.copy(enabled = false))
        }
        val recording = settings.enabled && acknowledged
        if (recording) {
            startupUploadConfigured =
                tryEnableAuditUploadAtStartup(
                    configureUpload = { runtime.configureAuditRuntime(uploadConsentGranted = it) },
                    reportRejected = { Log.w("WhiteNoiseAudit", "v5 audit upload unavailable; retaining local logs") },
                )
        }
        DictationDiagnostics.setEnabled(recording)
        DmCreationDiagnostics.setEnabled(recording)
    }

    /**
     * Starts or continues unshared recording for a new install, returning true while the deferred question owns
     * the recorder. Only an install that never answered either choice qualifies: no logs receipt, no renewal, the
     * recorder still at MDK's default off, and MDK still waiting for the first usage choice.
     */
    private suspend fun prepareInvitation(
        runtime: MarmotInterface,
        settings: AuditLogSettingsFfi,
    ): Boolean {
        if (!invitation.pending) {
            if (!neverAnswered(runtime, settings)) return false
            invitation.start()
        }
        if (invitation.recordingDue()) invitation.expire()
        val keep = invitation.recording
        if (settings.enabled != keep) runtime.setAuditLogSettings(settings.copy(enabled = keep))
        return true
    }

    /**
     * No logs receipt or renewal, recorder still off, and a usage receipt that was never saved. MDK reports a saved
     * grant as needing acceptance until the analytics config is applied, so the decision alone cannot tell.
     */
    private suspend fun neverAnswered(
        runtime: MarmotInterface,
        settings: AuditLogSettingsFfi,
    ): Boolean =
        !preferences.contains(revisionKey) &&
            !preferences.getBoolean(renewalKey, false) &&
            !settings.enabled &&
            runCatchingCancellable { runtime.usageDiagnosticsSettings().neverSaved() }.getOrDefault(false)
}

/** MDK's fresh-install receipt: no decision, no policy, never written and no legacy telemetry opt-in. */
internal fun UsageDiagnosticsSettingsFfi.neverSaved(): Boolean =
    decision == UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED &&
        updatedAtMs == 0L &&
        policyRevision.isEmpty() &&
        registryRevision.isEmpty() &&
        !previouslyEnabled

/** Keeps startup usable with local recording if native validation rejects the consented route. */
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal suspend fun tryEnableAuditUploadAtStartup(
    configureUpload: suspend (Boolean) -> Unit,
    reportRejected: () -> Unit,
): Boolean =
    try {
        configureUpload(true)
        true
    } catch (failure: CancellationException) {
        withContext(NonCancellable) {
            runCatching { configureUpload(false) }.exceptionOrNull()?.let(failure::addSuppressed)
        }
        throw failure
    } catch (failure: Exception) {
        // The route was cleared before this attempt. Clear again in case a
        // later native metadata call failed after enabling v5 delivery.
        try {
            configureUpload(false)
        } catch (clearFailure: Exception) {
            clearFailure.addSuppressed(failure)
            throw clearFailure
        }
        reportRejected()
        false
    }
