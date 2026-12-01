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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupSyncIndicator

/** The sentence that explains [this] state, shared by the row's description and the conversation's notice. */
@get:StringRes
internal val GroupSyncIndicator.message: Int
    get() =
        when (this) {
            GroupSyncIndicator.MayBeMissing -> R.string.group_sync_may_be_missing
            GroupSyncIndicator.Stalled -> R.string.group_sync_stalled
            GroupSyncIndicator.Delayed -> R.string.group_sync_delayed
            GroupSyncIndicator.CatchingUp -> R.string.group_sync_catching_up
        }

/**
 * The chat's sync state beside its title: a small ring while catching up, a warning while behind or stalled, and an
 * error mark when messages may be missing.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatRowSyncStatus(indicator: GroupSyncIndicator?) {
    if (indicator == null) return
    GroupSyncGlyph(indicator, size = 16.dp, modifier = Modifier.testTag("chat.row.sync.${indicator.name}"))
}

/** The glyph for [indicator] at [size], described by its message unless [describe] is false beside that text. */
@Suppress("FunctionNaming")
@Composable
internal fun GroupSyncGlyph(
    indicator: GroupSyncIndicator,
    size: Dp,
    modifier: Modifier = Modifier,
    describe: Boolean = true,
) {
    val description = if (describe) stringResource(indicator.message) else null
    val scheme = MaterialTheme.colorScheme
    when (indicator) {
        GroupSyncIndicator.CatchingUp ->
            Box(
                modifier.size(size).clearAndSetSemantics { description?.let { contentDescription = it } },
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
                contentDescription = description,
                modifier = modifier.size(size),
                tint = scheme.error,
            )
        GroupSyncIndicator.Stalled, GroupSyncIndicator.Delayed ->
            Icon(
                painter = painterResource(R.drawable.ic_warning),
                contentDescription = description,
                modifier = modifier.size(size),
                tint = scheme.onSurfaceVariant,
            )
    }
}
