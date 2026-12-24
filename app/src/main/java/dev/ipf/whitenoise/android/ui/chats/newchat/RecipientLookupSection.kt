package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEmptyState
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Search status and the two external lookups, shown below the matches of every recipient picker. Each lookup
 * names who receives the query, so tapping it is the person's decision to send it.
 */
@Composable
@Suppress("FunctionNaming") // Compose naming follows the framework convention.
internal fun RecipientLookupSection(
    feedback: RecipientLookupFeedback,
    actions: RecipientLookupActions,
    nobodyListed: Boolean,
    enabled: Boolean,
    onInvite: (() -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = WhiteNoiseSpacing.Related).testTag("people.search_status"),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
            if (nobodyListed) feedback.finished?.let { RecipientNobodyFound(it) }
            RecipientLookupStatus(feedback, actions, enabled)
        }
        RecipientLookupOffers(feedback, actions, enabled)
        if (onInvite != null && nobodyListed && feedback.isIdle) {
            TextButton(
                onInvite,
                Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
                enabled,
                contentPadding = PaddingValues(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            ) {
                Text(stringResource(R.string.new_message_invite_friend))
            }
        }
    }
}

/** Says whether only this device or everything the person asked for came up empty. */
@Composable
private fun RecipientNobodyFound(reach: RecipientSearchReach) {
    val everywhere = reach == RecipientSearchReach.Everywhere
    WhiteNoiseEmptyState(
        stringResource(if (everywhere) R.string.no_matches else R.string.user_search_device_empty),
        if (everywhere) stringResource(R.string.new_message_no_results_detail) else null,
        Modifier.fillMaxWidth(),
    )
}

/** The running lookup with Cancel, or each failed search with its own Retry. */
@Composable
private fun RecipientLookupStatus(
    feedback: RecipientLookupFeedback,
    actions: RecipientLookupActions,
    enabled: Boolean,
) {
    val directory = stringResource(R.string.user_search_directory_name)
    val retry = stringResource(R.string.retry)
    feedback.progress?.let { progress ->
        val message =
            when (progress) {
                RecipientLookupProgress.Directory -> stringResource(R.string.user_search_directory_searching, directory)
                is RecipientLookupProgress.Address ->
                    stringResource(R.string.user_search_address_searching, progress.domain)
            }
        RecipientLookupStatusRow(message, showProgress = true) {
            TextButton({ actions.cancel(progress) }, Modifier.testTag("people.lookup_cancel"), enabled) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
    if (feedback.addressFailed) {
        RecipientLookupStatusRow(stringResource(R.string.user_search_address_unverified)) {
            TextButton(actions.lookUpAddress, Modifier.testTag("people.retry_address"), enabled) { Text(retry) }
        }
    }
    if (feedback.directoryFailed || feedback.directoryIncomplete) {
        val message =
            if (feedback.directoryFailed) {
                stringResource(R.string.user_search_directory_failed, directory)
            } else {
                stringResource(R.string.user_search_incomplete)
            }
        RecipientLookupStatusRow(message) {
            TextButton(actions.searchDirectory, Modifier.testTag("people.retry"), enabled) { Text(retry) }
        }
    }
    if (feedback.deviceFailed) {
        RecipientLookupStatusRow(stringResource(R.string.user_search_device_failed)) {
            TextButton(actions.retryDevice, Modifier.testTag("people.retry_device"), enabled) { Text(retry) }
        }
    }
}

/** One running or failed lookup, with the action that stops or repeats it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RecipientLookupStatusRow(
    message: String,
    showProgress: Boolean = false,
    action: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = WhiteNoiseSpacing.SettingsSectionInset, end = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showProgress) LoadingIndicator(Modifier.size(WhiteNoiseSizes.ProgressInline))
        Text(
            message,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        action()
    }
}

/** The exact lookup comes first because it sends the address only to its own domain. */
@Composable
private fun RecipientLookupOffers(
    feedback: RecipientLookupFeedback,
    actions: RecipientLookupActions,
    enabled: Boolean,
) {
    val domain = feedback.offeredDomain
    if (domain == null && !feedback.offersDirectory) return
    val directory = stringResource(R.string.user_search_directory_name)
    val lookUpLabel = domain?.let { stringResource(R.string.user_search_address_action, it) }
    val directoryLabel = stringResource(R.string.user_search_directory_action, directory)
    SettingsGroup {
        if (lookUpLabel != null) {
            offerRow("address", lookUpLabel, R.drawable.ic_alternate_email, enabled, actions.lookUpAddress)
        }
        if (feedback.offersDirectory) {
            offerRow("directory", directoryLabel, R.drawable.ic_language, enabled, actions.searchDirectory)
        }
    }
}

/** One lookup row, tagged by the service it sends the query to. */
private fun SettingsGroupScope.offerRow(
    key: String,
    label: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) = row(key) { context ->
    SettingsAction(
        context = context,
        title = label,
        onClick = onClick,
        modifier = Modifier.testTag("people.lookup.$key"),
        enabled = enabled,
        leading = { SettingsLeadingIcon(icon) },
        titleCanContainEmoji = false,
    )
}
