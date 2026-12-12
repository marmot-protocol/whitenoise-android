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
) {
    val parsedLink = remember(url) { parsedOpenableMarkdownLink(url) }
    val currentOnConfirm by rememberUpdatedState(onConfirm)
    WhiteNoiseAlertDialog(
        ownerKey = url,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.link_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                parsedLink?.effectiveAuthority?.let { authority ->
                    Text(authority, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                if (showWholeDestination) {
                    // Nothing the reader approves is hidden: the whole destination scrolls instead of clipping.
                    Text(
                        markdownSafeDisplayText(parsedLink?.destination ?: url, Int.MAX_VALUE),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.heightIn(max = 240.dp).fadingVerticalScroll(),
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
        )
    }
}
