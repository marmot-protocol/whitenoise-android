@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.diagnosticsInvitation
import dev.ipf.whitenoise.android.state.setTelemetryEnabled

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
