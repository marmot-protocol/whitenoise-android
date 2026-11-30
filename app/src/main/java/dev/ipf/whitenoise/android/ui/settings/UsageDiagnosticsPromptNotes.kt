@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.diagnosticsInvitation

/** Renewal and unshared-log notes below the choices, then loading/save feedback. */
@Composable
internal fun UsageDiagnosticsPromptNotes(
    appState: WhiteNoiseAppState,
    showFeedback: Boolean,
) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (appState.auditUploadConsentRequired) {
            Text(stringResource(R.string.audit_upload_renew), style = MaterialTheme.typography.bodySmall)
        }
        if (appState.diagnosticsInvitation.recording) {
            Text(stringResource(R.string.diagnostics_unshared_logs_note), style = MaterialTheme.typography.bodySmall)
        }
        if (showFeedback) UsageDiagnosticsFeedback(appState)
    }
}
