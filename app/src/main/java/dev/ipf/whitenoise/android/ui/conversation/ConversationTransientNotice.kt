package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.TransientNotice
import dev.ipf.whitenoise.android.ui.common.TopNoticeRegion
import dev.ipf.whitenoise.android.ui.common.rememberTopNoticeSlot

/**
 * The conversation's temporary-banner slot: its own row below the stable app bar and playback strip. Keeping it out
 * of the transcript overlay prevents a banner from covering day separators, loading rows and empty states at any
 * font scale, and keeping it at the top leaves the composer's height, line capacity and position untouched while
 * the transcript absorbs the row (#3312). While this conversation owns the banners it shows its own scoped notices,
 * app-wide confirmations and snackbars, and a notice scoped to any other conversation never renders here. The
 * chat's lasting [persistentNotice], such as the admin's linked-devices banner, sits below them.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationTransientNoticeLayout(
    notice: TransientNotice?,
    accountRef: String?,
    groupIdHex: String,
    modifier: Modifier = Modifier,
    persistentNotice: @Composable () -> Unit = {},
    content: @Composable BoxScope.() -> Unit,
) {
    val slot = rememberTopNoticeSlot()
    Column(modifier.fillMaxSize()) {
        // Notices share the transcript's reading column on a very wide pane. The region stays a direct child
        // of this column so its zIndex keeps a hanging confirmation drawn over the transcript.
        TopNoticeRegion(
            slot = slot,
            modifier = Modifier.conversationReadingColumn(),
            notice = notice,
            scope = accountRef?.let { ConversationNoticeDestination(it, groupIdHex) },
        )
        Column(Modifier.conversationReadingColumn()) { persistentNotice() }
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            content = content,
        )
    }
}
