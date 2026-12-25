package dev.ipf.whitenoise.android.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

/**
 * A persistent error inside content: [WhiteNoiseCallout] in its error tone with the shared Copy, Retry and Dismiss
 * actions. [report] is the privacy-safe diagnostic text Copy puts on the clipboard; without it there is no Copy.
 */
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
    val style = calloutStyle(isError)
    val bottomPadding = if (content != null) Dimens.spaceXs else Dimens.spaceMd
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = style.containerColor,
        contentColor = style.contentColor,
        border = style.border,
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier =
                Modifier.padding(
                    start = WhiteNoiseSpacing.CompactScreenMargin,
                    end = WhiteNoiseSpacing.CompactScreenMargin,
                    top = Dimens.spaceMd,
                    bottom = bottomPadding,
                ),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            verticalAlignment = Alignment.Top,
        ) {
            if (leading != null) {
                leading()
            } else {
                Icon(
                    painterResource(icon),
                    contentDescription = null,
                    tint = style.accentColor,
                    modifier = Modifier.size(CalloutIconSize),
                )
            }
            Column(Modifier.weight(1f)) {
                title?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = style.accentColor) }
                text?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (content != null) {
                    val contentModifier =
                        if (title != null || text != null) Modifier.padding(top = Dimens.spaceXs) else Modifier
                    Column(
                        modifier = contentModifier,
                        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                    ) { content() }
                }
            }
            trailing?.invoke()
        }
    }
}

private data class CalloutStyle(
    val containerColor: Color,
    val contentColor: Color,
    val border: BorderStroke?,
    val accentColor: Color,
)

@Composable
private fun calloutStyle(isError: Boolean): CalloutStyle {
    val amoled = isAmoledSurfaceTheme()
    val scheme = MaterialTheme.colorScheme
    return when {
        isError && amoled ->
            CalloutStyle(
                containerColor = scheme.surface,
                contentColor = scheme.onSurface,
                border = BorderStroke(1.dp, scheme.error),
                accentColor = scheme.error,
            )
        isError ->
            CalloutStyle(
                containerColor = scheme.errorContainer,
                contentColor = scheme.onErrorContainer,
                border = null,
                accentColor = scheme.onErrorContainer,
            )
        else ->
            CalloutStyle(
                containerColor = if (amoled) scheme.surface else scheme.surfaceContainer,
                contentColor = scheme.onSurfaceVariant,
                border = amoledOutlineBorder(),
                accentColor = scheme.onSurfaceVariant,
            )
    }
}

private val CalloutIconSize = 24.dp
