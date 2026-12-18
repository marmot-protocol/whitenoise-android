@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.diagnosticsInvitation
import dev.ipf.whitenoise.android.state.setTelemetryEnabled

/** Runtime-local ownership of a disappearing sheet, not a persisted consent decision. */
internal class StartupDiagnosticsCloseState {
    var prompt by mutableStateOf(StartupDiagnosticsPromptState.AWAITING_RECEIPT)
    var failed by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set

    /** The chat-list invitation opened this sheet; its request ends when the sheet next closes. */
    var invitationShown = false
    private var revision = 0L
    private var closing = false
    private var hideFinished = false
    private var pendingAudit = false
    private var pendingUsage = false

    /** An explicit choice supersedes any close in flight and pins the sheet open as a choice. */
    fun choiceStarted() {
        revision += 1
        closing = false
        failed = false
        busy = false
        prompt = StartupDiagnosticsPromptState.CHOICE
    }

    /** Starts one close transaction for the declines still pending, or returns null while one runs or failed. */
    fun begin(
        auditRequired: Boolean,
        usageRequired: Boolean,
    ): Long? {
        if (busy || failed) return null
        revision += 1
        closing = true
        hideFinished = false
        pendingAudit = auditRequired
        pendingUsage = usageRequired
        busy = true
        return revision
    }

    /** Records that the hide animation finished, publishing the close's result if it has settled. */
    fun hidden() {
        if (!closing) return
        hideFinished = true
        prompt = if (failed) StartupDiagnosticsPromptState.CLOSE_ERROR else StartupDiagnosticsPromptState.CLOSED
    }

    /** Writes the pending audit decline before the usage decline, ignoring a superseded attempt. */
    suspend fun save(
        attempt: Long,
        current: () -> Boolean,
        audit: suspend () -> Boolean,
        usage: suspend () -> Boolean,
    ) {
        if (attempt == revision && current()) {
            if (pendingAudit) {
                val saved = audit()
                if (attempt != revision || !current()) return
                pendingAudit = !saved
            }
            if (pendingUsage && !pendingAudit) {
                val saved = usage()
                if (attempt != revision || !current()) return
                pendingUsage = !saved
            }
            failed = pendingAudit || pendingUsage
            busy = false
            if (hideFinished) {
                prompt = if (failed) StartupDiagnosticsPromptState.CLOSE_ERROR else StartupDiagnosticsPromptState.CLOSED
            }
        }
    }

    /**
     * Leaves a failed close unsaved for this runtime once no retry is running.
     *
     * Nothing is written and nothing is granted: MDK still reports the unsaved usage receipt as
     * requiring a choice, and an unsaved audit acknowledgement keeps uploads off, so collection
     * stays off and the next launch asks again. A newer close/choice/retry ignores this.
     */
    fun dismissFailed() {
        if (!failed || busy) return
        revision += 1
        closing = false
        failed = false
        prompt = StartupDiagnosticsPromptState.CLOSED
    }

    /** Re-arms the failed close's pending writes for one more attempt, or returns null while busy. */
    fun retry(): Long? {
        if (!failed || busy) return null
        failed = false
        busy = true
        return revision
    }
}

/** Retains presentation ownership across Activities and replaces it at a native runtime boundary. */
internal class StartupDiagnosticsCloseOwner {
    private var generation: Int? = null
    private var owner = StartupDiagnosticsCloseState()

    /** Returns the close state for [runtimeGeneration], replacing it when the native runtime changes. */
    operator fun invoke(runtimeGeneration: Int): StartupDiagnosticsCloseState {
        if (generation != runtimeGeneration) {
            generation = runtimeGeneration
            owner = StartupDiagnosticsCloseState()
        }
        return owner
    }
}

/** Why startup owns a diagnostics sheet; only a read-error-only sheet can resolve itself. */
internal enum class StartupDiagnosticsPromptState {
    AWAITING_RECEIPT,
    CLOSED,
    CHOICE,
    READ_ERROR,
    CLOSE_ERROR,
    ;

    /** Whether startup currently owns a sheet. */
    val visible: Boolean get() = this == CHOICE || this == READ_ERROR || this == CLOSE_ERROR

    /** A real renewal stays open for both choices even after the first choice is persisted. */
    fun refreshed(
        decisionLoaded: Boolean,
        choiceRequired: Boolean,
        readFailed: Boolean,
    ): StartupDiagnosticsPromptState =
        when (this) {
            AWAITING_RECEIPT ->
                when {
                    !decisionLoaded -> this
                    choiceRequired -> CHOICE
                    readFailed -> READ_ERROR
                    else -> CLOSED
                }

            READ_ERROR ->
                when {
                    choiceRequired -> CHOICE
                    decisionLoaded && !readFailed -> CLOSED
                    else -> this
                }

            CHOICE, CLOSED, CLOSE_ERROR -> this
        }
}

/** The actual startup sheet owner remains mounted while its close writes finish. */
@Composable
internal fun StartupUsageDiagnosticsPrompt(
    appState: WhiteNoiseAppState,
    owner: StartupDiagnosticsCloseState =
        remember(appState, appState.runtimeGeneration) { StartupDiagnosticsCloseState() },
) {
    val generation = appState.runtimeGeneration
    val invitation = appState.diagnosticsInvitation
    LaunchedEffect(
        generation,
        appState.diagnostics.snapshot,
        appState.diagnostics.failed,
        appState.auditUploadConsentRequired,
        invitation.pending,
    ) {
        owner.prompt =
            owner.prompt.refreshed(
                decisionLoaded = appState.diagnostics.snapshot != null || appState.diagnostics.failed,
                // A new install is asked later from the chat-list card, never at startup.
                choiceRequired =
                    (appState.diagnostics.requiresChoice && !invitation.pending) || appState.auditUploadConsentRequired,
                readFailed = appState.diagnostics.failed,
            )
    }
    // The card's Review opens this sheet; the request ends once the sheet has closed and its writes settled.
    LaunchedEffect(invitation.openRequested, owner.prompt, owner.busy) {
        if (invitation.openRequested && !owner.prompt.visible && !owner.busy) {
            if (owner.invitationShown) {
                owner.invitationShown = false
                invitation.openRequested = false
            } else {
                owner.invitationShown = true
                owner.choiceStarted()
            }
        }
    }

    /** Saves the diagnostics opt-out for [attempt], applying it only while this runtime generation is current. */
    fun save(attempt: Long) {
        appState.launchMutation {
            owner.save(
                attempt,
                current = { appState.runtimeGeneration == generation },
                audit = { appState.setAuditLogsEnabled(false) },
                usage = { appState.setTelemetryEnabled(false) },
            )
        }
    }
    if (owner.prompt.visible) {
        key(owner.prompt == StartupDiagnosticsPromptState.CLOSE_ERROR) {
            UsageDiagnosticsPrompt(
                appState = appState,
                onChoiceStarted = owner::choiceStarted,
                onCloseStarted = {
                    owner
                        .begin(
                            auditRequired = appState.auditUploadConsentRequired || invitation.pending,
                            usageRequired = appState.diagnostics.requiresChoice,
                        )?.let(::save)
                },
                closeFailed = owner.failed || owner.prompt == StartupDiagnosticsPromptState.CLOSE_ERROR,
                closeBusy = owner.busy,
                onRetryClose = { owner.retry()?.let(::save) },
                onDismissFailedClose = owner::dismissFailed,
                onDone = owner::hidden,
            )
        }
    }
}
