package dev.ipf.whitenoise.android.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * A persistent error inside content: [WhiteNoiseCallout] in its error tone with the shared Copy, Retry and Dismiss
 * actions. [report] is the privacy-safe diagnostic text Copy puts on the clipboard; without it there is no Copy.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun ErrorCallout(
    message: String?,
    report: String?,
    modifier: Modifier = Modifier,
    title: String? = null,
    onRetry: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    messageModifier: Modifier = Modifier,
) {
    val clipboard = rememberClipboardCopier()
    WhiteNoiseCallout(
        modifier = modifier,
        title = title,
        icon = R.drawable.ic_error,
        isError = true,
        content = {
            if (message != null) {
                CompositionLocalProvider(publicSelectionClipboard()) {
                    SelectionContainer(messageModifier) { Text(message, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (report != null || onRetry != null || onDismiss != null) {
                FlowRow {
                    if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                    if (report != null) {
                        IconButton(
                            onClick = { clipboard.copy(report) },
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_content_copy),
                                contentDescription = stringResource(R.string.copy),
                            )
                        }
                    }
                    if (onDismiss != null) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.dismiss),
                            )
                        }
                    }
                }
            }
        },
    )
}

/** Keeps a loaded surface visible while exposing copy and optional retry actions. */
@Suppress("FunctionNaming")
@Composable
internal fun InlineErrorBanner(
    error: ErrorPresentation,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    ErrorCallout(
        message = error.message.resolve(context),
        report = error.report,
        modifier =
            modifier.padding(
                horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                vertical = WhiteNoiseSpacing.Related,
            ),
        onRetry = onRetry.takeIf { error.retryable },
    )
}

/** Informational notices share a quiet surface; actions and live announcements belong to callers. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
fun WhiteNoiseCallout(
    modifier: Modifier = Modifier,
    text: String? = null,
    title: String? = null,
    @DrawableRes icon: Int = R.drawable.ic_info,
    isError: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainer,
        contentColor =
            if (isError) {
                MaterialTheme.colorScheme.onErrorContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(WhiteNoiseSpacing.CompactScreenMargin),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
            verticalAlignment = Alignment.Top,
        ) {
            if (leading != null) {
                leading()
            } else {
                Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(CalloutIconSize))
            }
            Column(Modifier.weight(1f)) {
                title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                text?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (content != null) {
                    Column(
                        modifier =
                            if (title != null || text != null) {
                                Modifier.padding(top = WhiteNoiseSpacing.Related)
                            } else {
                                Modifier
                            },
                        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                    ) { content() }
                }
            }
            trailing?.invoke()
        }
    }
}

private val CalloutIconSize = 24.dp
