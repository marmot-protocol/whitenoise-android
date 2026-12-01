package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.GroupSyncIndicator
import dev.ipf.whitenoise.android.ui.conversation.ConversationSyncDetailsSheet
import dev.ipf.whitenoise.android.ui.conversation.GroupConvergenceNotice
import dev.ipf.whitenoise.android.ui.conversation.GroupRecoveryCard

/** Actual sync details sheet for a stalled chat whose convergence is parked; no native recovery runs. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroSyncDetailsPresentation(fixture: MaestroPresentationFixture) {
    check(fixture.scenario == "modal-syncdetails-stalled") { "Unknown sync details presentation" }
    ConversationSyncDetailsSheet(activity = GroupSyncIndicator.Stalled, onDismiss = { fixture.finish("close") }) {
        GroupRecoveryCard(
            status = null,
            busy = false,
            inviterName = { it },
            inviterIdentity = { it },
            onConfirm = { error("No rejoin invitation is supplied") },
            onDecline = { error("No rejoin invitation is supplied") },
            convergence = GroupConvergenceNotice(parked = true),
            onRetryConvergence = { fixture.record("retry-convergence") },
        )
    }
}
