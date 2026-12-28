@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.formatExactTimestamp
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.rememberDisplayZone
import dev.ipf.whitenoise.android.ui.common.rememberedRelativeTime
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.settings.SettingsRowSupportingText
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsValue

internal const val PROFILE_GROUP_LAST_MESSAGE_TAG = "profile-group-last-message"

internal const val PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG = "profile-group-last-message-open"

internal const val PROFILE_GROUP_LAST_MESSAGE_RETRY_TAG = "profile-group-last-message-retry"

/** Glyph box shared by the row states, so the group does not change height as it settles. */
private val ProfileLastMessageGlyphSize = 24.dp

/**
 * The member's latest locally stored message in this group (#4892). A found row opens the
 * conversation focused on that message; every other state is read-only and never claims the member
 * has no messages, because this account only knows what this device received and still keeps.
 */
@Composable
internal fun ProfileGroupLastMessageRow(
    state: ProfileGroupLastMessageUiState,
    onOpen: (messageIdHex: String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().testTag(PROFILE_GROUP_LAST_MESSAGE_TAG)) {
        SettingsSection(stringResource(R.string.profile_last_message_section))
        SettingsGroup {
            when (state) {
                ProfileGroupLastMessageUiState.Loading ->
                    row("last_message_loading") { row ->
                        SettingsValue(
                            row,
                            title = stringResource(R.string.profile_last_message),
                            value = stringResource(R.string.profile_last_message_loading),
                            leading = {
                                CircularProgressIndicator(
                                    Modifier.size(ProfileLastMessageGlyphSize),
                                    strokeWidth = 2.dp,
                                )
                            },
                        )
                    }
                is ProfileGroupLastMessageUiState.Found ->
                    row("last_message") { row -> ProfileLastMessageFoundRow(row, state, onOpen) }
                ProfileGroupLastMessageUiState.Exhausted ->
                    row("last_message_none") { row ->
                        SettingsValue(
                            row,
                            title = stringResource(R.string.profile_last_message),
                            value = stringResource(R.string.profile_last_message_none),
                            leading = { SettingsLeadingIcon(R.drawable.ic_chat) },
                        )
                    }
                ProfileGroupLastMessageUiState.Unavailable ->
                    row("last_message_retry") { row ->
                        SettingsAction(
                            row,
                            title = stringResource(R.string.retry),
                            onClick = onRetry,
                            subtitle = stringResource(R.string.profile_last_message_unavailable),
                            leading = { SettingsLeadingIcon(R.drawable.ic_refresh) },
                            modifier = Modifier.testTag(PROFILE_GROUP_LAST_MESSAGE_RETRY_TAG),
                        )
                    }
            }
        }
    }
}

/**
 * The tappable found row: the localized relative posting time above the preview, with the exact
 * timestamp folded into the merged accessibility description so TalkBack speaks when it was sent
 * as well as what it says (#4892). An unusable stamp leaves the natural merged reading in place.
 */
@Composable
private fun ProfileLastMessageFoundRow(
    row: SettingsRowContext,
    state: ProfileGroupLastMessageUiState.Found,
    onOpen: (String) -> Unit,
) {
    val previewText =
        state.preview.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.profile_last_message_attachment)
    val relative = rememberedRelativeTime(state.timelineAtSeconds).takeIf { it.isNotBlank() }
    val locale = LocalConfiguration.current.locales[0]
    val zone = rememberDisplayZone()
    val exact =
        remember(state.timelineAtSeconds, zone, locale) {
            formatExactTimestamp(state.timelineAtSeconds, zone, locale)
        }
    val description =
        if (exact.isBlank()) {
            null
        } else {
            stringResource(R.string.profile_last_message_description, exact, previewText)
        }
    val openModifier = Modifier.testTag(PROFILE_GROUP_LAST_MESSAGE_OPEN_TAG)
    SettingsLink(
        row,
        title = stringResource(R.string.profile_last_message),
        onClick = { onOpen(state.messageIdHex) },
        modifier =
            if (description == null) {
                openModifier
            } else {
                openModifier.semantics(mergeDescendants = true) { contentDescription = description }
            },
        leading = { SettingsLeadingIcon(R.drawable.ic_chat) },
        supportingContent = {
            Column {
                if (relative != null) SettingsRowSupportingText(relative, editable = true)
                EmojiLabel(
                    previewText,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}
