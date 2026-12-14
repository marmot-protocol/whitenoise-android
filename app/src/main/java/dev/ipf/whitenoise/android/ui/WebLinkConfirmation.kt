package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/** Shared confirmation preserves the Markdown destination display and authority emphasis. */
@Composable
@Suppress("FunctionNaming")
internal fun WebLinkConfirmation(
    url: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    showWholeDestination: Boolean = false,
    verdict: MarkdownLinkVerdictFfi.External? = null,
) {
    val parsedLink = remember(url) { parsedOpenableMarkdownLink(url) }
    val currentOnConfirm by rememberUpdatedState(onConfirm)
    WhiteNoiseAlertDialog(
        ownerKey = url,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.link_confirm_title)) },
        text = {
            val disclose = !verdict?.confirmationReasons.isNullOrEmpty()
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = if (disclose) Modifier.heightIn(max = 240.dp).fadingVerticalScroll() else Modifier,
            ) {
                val host = verdict?.displayHost
                (host?.ascii ?: parsedLink?.effectiveAuthority)?.let { authority ->
                    Text(authority, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                if (host != null && host.unicode != host.ascii) {
                    Text(host.unicode, style = MaterialTheme.typography.titleSmall)
                }
                verdict?.confirmationReasons?.forEach { reason ->
                    Text(stringResource(reason.disclosure()), style = MaterialTheme.typography.bodyMedium)
                }
                if (showWholeDestination) {
                    // Nothing the reader approves is hidden: the whole destination scrolls instead of clipping.
                    Text(
                        markdownSafeDisplayText(parsedLink?.destination ?: url, Int.MAX_VALUE),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = if (disclose) Modifier else Modifier.heightIn(max = 240.dp).fadingVerticalScroll(),
                    )
                } else {
                    Text(
                        markdownSafeDisplayText(parsedLink?.destination ?: url),
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { close { currentOnConfirm() } }) {
                Text(stringResource(R.string.link_confirm_open))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Confirms a pending Markdown link showing the full scrollable destination before opening (#5074). */
@Composable
@Suppress("FunctionNaming")
internal fun MarkdownPendingLinkConfirmation(
    url: String?,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
    verdict: MarkdownLinkVerdictFfi.External? = null,
) {
    val currentOnOpen by rememberUpdatedState(onOpen)
    url?.let { target ->
        WebLinkConfirmation(
            url = target,
            onDismiss = onDismiss,
            onConfirm = {
                onDismiss()
                currentOnOpen(target)
            },
            showWholeDestination = true,
            verdict = verdict,
        )
    }
}

/** A single URL can require several independent warnings, including for additional email recipients. */
internal fun MarkdownLinkConfirmationReasonFfi.disclosure(): Int =
    when (this) {
        MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL -> R.string.link_reason_label
        MarkdownLinkConfirmationReasonFfi.LABEL_HIDDEN_CHARACTERS -> R.string.link_reason_controls
        MarkdownLinkConfirmationReasonFfi.INTERNATIONALIZED_HOST -> R.string.link_reason_international
        MarkdownLinkConfirmationReasonFfi.IP_ADDRESS_HOST -> R.string.link_reason_address
        MarkdownLinkConfirmationReasonFfi.NON_PUBLIC_HOST -> R.string.link_reason_private
        MarkdownLinkConfirmationReasonFfi.USERINFO -> R.string.link_reason_credentials
        MarkdownLinkConfirmationReasonFfi.NON_DEFAULT_PORT -> R.string.link_reason_port
    }
