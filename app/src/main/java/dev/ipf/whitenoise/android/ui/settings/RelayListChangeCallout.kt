package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind

/** Displays what changed in a published list without offering to publish it again. */
@Composable
internal fun RelayListChangeCallout(change: RelayListChange) {
    val added =
        change.added.takeIf { it.isNotEmpty() }?.let {
            stringResource(R.string.relay_review_added, it.joinToString())
        }
    val removed =
        change.removed.takeIf { it.isNotEmpty() }?.let {
            stringResource(R.string.relay_review_removed, it.joinToString())
        }
    val title =
        when (change.kind) {
            RelayListKind.Inbox -> R.string.relay_review_inbox_changes
            RelayListKind.Nip65 -> R.string.relay_review_profile_changes
        }
    SettingsCallout(
        title = stringResource(title),
        text = listOfNotNull(added, removed).joinToString("\n"),
        modifier = Modifier.testTag("relay.review.${change.kind.name}"),
        icon = R.drawable.ic_warning,
    )
}
