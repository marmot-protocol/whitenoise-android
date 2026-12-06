package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.io.File
import java.util.WeakHashMap

/**
 * The audit-log export, from the acknowledgement or file choice through to the destination, owned by the app state
 * rather than by one Diagnostics composition.
 *
 * Staging and the document write run on the app-lifetime mutation scope, so they can end after a locale, font or
 * theme change has recreated the screen. Publishing here lets them reach the screen that is showing when they end,
 * and a new process starts with no export claimed. One export at a time: each preparation clears the shared staging
 * directory, so two overlapping exports would delete each other's archive. All callers run on the main thread, as
 * does WhiteNoiseAppState.launchMutation.
 */
internal class AuditLogExportState {
    /** True while an export owns the flow, so the stored-log actions stay disabled. */
    var inFlight by mutableStateOf(false)
        private set

    /** The archive waiting for the reader's destination choice, or null when none waits. */
    var stagedArchivePath by mutableStateOf<String?>(null)
        private set

    /**
     * Claims the flow and stages one archive on [launcher]. Preparation rethrows cancellation, so the claim is
     * released in a `finally` unless an archive was staged.
     */
    fun stage(
        launcher: (suspend () -> Unit) -> Unit,
        prepare: suspend () -> File?,
    ) {
        inFlight = true
        launcher {
            var staged = false
            try {
                stagedArchivePath = prepare()?.absolutePath
                staged = stagedArchivePath != null
            } finally {
                if (!staged) inFlight = false
            }
        }
    }

    /** Claims the flow for an archive the file chooser already staged. */
    fun offer(archive: File) {
        inFlight = true
        stagedArchivePath = archive.absolutePath
    }

    /** Hands the staged archive to a destination; the flow stays claimed until [finish] or [write] ends it. */
    fun takeStagedArchive(): String? = stagedArchivePath.also { stagedArchivePath = null }

    /** Ends the export without writing anything. */
    fun finish() {
        stagedArchivePath = null
        inFlight = false
    }

    /** Writes the archive to the picked destination on [launcher], ending the export when the write ends. */
    fun write(
        launcher: (suspend () -> Unit) -> Unit,
        block: suspend () -> Unit,
    ) {
        inFlight = true
        launcher {
            try {
                block()
            } finally {
                inFlight = false
            }
        }
    }
}

// Values hold no AppState reference, so a disposed application state can leave the weak registry.
private val auditLogExports = WeakHashMap<WhiteNoiseAppState, AuditLogExportState>()

/** The one audit-log export of this app state, shared by every Diagnostics composition while the process lives. */
internal val WhiteNoiseAppState.auditLogExport: AuditLogExportState
    get() = synchronized(auditLogExports) { auditLogExports.getOrPut(this) { AuditLogExportState() } }
