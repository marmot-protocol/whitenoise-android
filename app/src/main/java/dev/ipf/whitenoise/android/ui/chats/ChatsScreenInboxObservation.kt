package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.state.ProductObservation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.recordProductObservation

/** Records that the inbox was shown once per composition of the Chats screen. */
@Composable
internal fun recordInboxObservationEffect(appState: WhiteNoiseAppState) {
    LaunchedEffect(Unit) { appState.recordProductObservation(ProductObservation.INBOX) }
}
