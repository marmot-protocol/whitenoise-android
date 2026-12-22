package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.ui.common.TopNoticeRegion
import dev.ipf.whitenoise.android.ui.common.rememberTopNoticeSlot

/**
 * Temporary banners sit below the app bar and playback strip, clear of the composer (#3312). Measured feedback
 * comes first, then the chat's lasting [persistentNotice]. Compact notices hang below both, clear of their actions.
 * The owning conversation shows its scoped notices and app-wide feedback in this one slot.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationTransientNoticeLayout(
    notice: TransientNotice?,
    accountRef: String?,
    groupIdHex: String,
    modifier: Modifier = Modifier,
    persistentNotice: @Composable () -> Unit = {},
    composerOverlap: Dp = 0.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val dictationSendBlocked = (notice?.title as? AppText.Resource)?.resId == R.string.dictation_send_blocked
    val slot = rememberTopNoticeSlot(overlayInformation = dictationSendBlocked)
    Column(modifier.fillMaxSize()) {
        // Notices share the transcript's reading column on a very wide pane. The region stays a direct child
        // of this column so its zIndex keeps a hanging confirmation drawn over the transcript.
        TopNoticeRegion(
            slot = slot,
            modifier = Modifier.conversationReadingColumn(),
            notice = notice,
            scope = accountRef?.let { ConversationNoticeDestination(it, groupIdHex) },
            beforeOverlay = persistentNotice,
            informationBottomOverlap = composerOverlap,
        )
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            content = content,
        )
    }
}
