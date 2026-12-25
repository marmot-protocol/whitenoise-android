package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.LocalProfileOpening

/** Opens a person mentioned in a text attachment as part of the conversation the attachment is in. */
@Composable
internal fun textAttachmentProfileTap(appState: WhiteNoiseAppState): (String) -> Unit {
    val opening = LocalProfileOpening.current
    return { npub -> opening { appState.presentProfile(npub) } }
}
