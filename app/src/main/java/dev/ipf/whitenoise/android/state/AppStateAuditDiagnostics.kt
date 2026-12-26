package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/** Gives the diagnostics screen a fresh controller bound to the runtime it opened with. */
internal fun WhiteNoiseAppState.auditDiagnosticsSettings(): AuditDiagnosticsSettings {
    val generation = runtimeGeneration
    return AuditDiagnosticsSettings(
        loadRetention = { auditDiagnosticsIo(generation) { auditLogRetention() } },
        saveRetention = { days, confirmedShortening ->
            auditDiagnosticsIo(generation) {
                val current = auditLogRetention()
                check(days >= current.maxAgeDays || confirmedShortening) {
                    "Audit retention shortening requires confirmation"
                }
                if (days == current.maxAgeDays) {
                    current
                } else {
                    // A wipe can finish while the read is pending, so check again before writing.
                    requireAuditRuntime(this, generation)
                    setAuditLogRetention(current.copy(maxAgeDays = days))
                }
            }
        },
        loadDelivery = {
            auditDiagnosticsIo(generation) {
                if (auditUploadConsent.granted && auditLogSettings().enabled) {
                    summarizeAuditDelivery(auditDeliveryStatusV5())
                } else {
                    AuditDeliverySummary(AuditDeliveryState.OFF)
                }
            }
        },
        retryDelivery = {
            auditDiagnosticsIo(generation) {
                val sharingEnabled = auditUploadConsent.granted && auditLogSettings().enabled
                if (sharingEnabled && auditDeliveryStatusV5().any { it.destinationConfigured && it.paused }) {
                    // Consent changes hold this lock, so a revocation cannot land between the check and the retry.
                    auditLogSettingsMutex.withLock {
                        requireAuditRuntime(this, generation)
                        if (auditUploadConsent.granted) postAuditLogTrackerUpdateV5()
                    }
                }
            }
        },
    )
}

/** Cancels work whose screen was opened on [generation] once [runtime] has been replaced or an account wiped. */
private fun WhiteNoiseAppState.requireAuditRuntime(
    runtime: MarmotInterface,
    generation: Int,
) {
    if (generation != runtimeGeneration || runtime !== marmotOrNull()) {
        throw CancellationException("Audit settings runtime changed")
    }
}

/** Runs against the captured runtime generation so a replaced screen cannot act on its successor. */
private suspend fun <T> WhiteNoiseAppState.auditDiagnosticsIo(
    generation: Int,
    block: suspend MarmotInterface.() -> T,
): T =
    marmotIo {
        requireAuditRuntime(this, generation)
        block()
    }
