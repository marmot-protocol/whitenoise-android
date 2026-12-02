package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupSyncIndicator

/** The sentence that explains this state in the conversation. */
@get:StringRes
internal val GroupSyncIndicator.message: Int
    get() =
        when (this) {
            GroupSyncIndicator.MayBeMissing -> R.string.group_sync_may_be_missing
            GroupSyncIndicator.Stalled -> R.string.group_sync_stalled
            GroupSyncIndicator.Delayed -> R.string.group_sync_delayed
            GroupSyncIndicator.CatchingUp -> R.string.group_sync_catching_up
        }

/** A title-line glyph whose description is included in the containing chat row's semantics. */
@Suppress("FunctionNaming")
@Composable
internal fun ChatRowSyncStatus(indicator: GroupSyncIndicator?) {
    if (indicator == null) return
    val labelRes =
        when (indicator) {
            GroupSyncIndicator.MayBeMissing -> R.string.chat_row_sync_may_be_missing
            GroupSyncIndicator.Stalled -> R.string.chat_row_sync_stalled
            GroupSyncIndicator.Delayed -> R.string.chat_row_sync_delayed
            GroupSyncIndicator.CatchingUp -> R.string.chat_row_sync_catching_up
        }
    val label = stringResource(labelRes)
    Box(Modifier.semantics { contentDescription = label }) {
        GroupSyncGlyph(indicator, size = 16.dp)
    }
}

/** Sync glyph described by the chat row or the visible conversation notice. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupSyncGlyph(
    indicator: GroupSyncIndicator,
    size: Dp,
) {
    val scheme = MaterialTheme.colorScheme
    when (indicator) {
        GroupSyncIndicator.CatchingUp ->
            Box(
                Modifier.size(size).clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(size - 4.dp),
                    color = scheme.onSurfaceVariant,
                    strokeWidth = 1.5.dp,
                )
            }
        GroupSyncIndicator.MayBeMissing ->
            Icon(
                painter = painterResource(R.drawable.ic_error),
                contentDescription = null,
                modifier = Modifier.size(size),
                tint = scheme.error,
            )
        GroupSyncIndicator.Stalled, GroupSyncIndicator.Delayed ->
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = null,
                modifier = Modifier.size(size),
                tint = scheme.onSurfaceVariant,
            )
    }
}
