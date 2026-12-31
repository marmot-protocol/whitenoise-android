package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

private const val DISABLED_CONTENT_ALPHA = 0.38f
private const val AMOLED_SECONDARY_OUTLINE_ALPHA = 0.45f
private const val AMOLED_SECONDARY_CONTENT_ALPHA = 0.78f

/**
 * Primary task button: 56 dp tall, 24/8 dp padding, optional in-progress state that keeps the filled look and
 * replaces the content with a spinner and [loadingLabel] announced politely.
 */
@Composable
fun WhiteNoiseButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    loadingLabel: String? = null,
    contentPadding: PaddingValues = WhiteNoiseButtonDefaults.TaskContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    require(!loading || !loadingLabel.isNullOrBlank()) { "A loading primary button needs a visible progress label." }
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = WhiteNoiseButtonDefaults.TaskHeight).announcedProgress(loading),
        enabled = enabled && !loading,
        colors = WhiteNoiseButtonDefaults.colors(loading),
        border = amoledOutlineBorder(enabled || loading),
        contentPadding = contentPadding,
    ) {
        if (loading) LoadingContent(checkNotNull(loadingLabel)) else content()
    }
}

/** Tells a screen reader, politely, that the button's own action is under way. */
@Composable
private fun Modifier.announcedProgress(loading: Boolean): Modifier {
    val inProgressDescription = stringResource(R.string.button_in_progress)
    return semantics {
        if (loading) {
            stateDescription = inProgressDescription
            liveRegion = LiveRegionMode.Polite
        }
    }
}

/**
 * The spinner and [label] a button shows in place of its content while its action is under way. Where both do not
 * fit on one line, as with large text in a narrow button, the label moves below the spinner instead of breaking.
 */
@Composable
private fun LoadingContent(label: String) {
    FlowRow(horizontalArrangement = Arrangement.Center) {
        CircularProgressIndicator(
            modifier =
                Modifier
                    .align(Alignment.CenterVertically)
                    .size(WhiteNoiseButtonDefaults.LoadingIndicatorSize)
                    .clearAndSetSemantics { },
            color = LocalContentColor.current,
            strokeWidth = 2.dp,
        )
        Spacer(Modifier.width(WhiteNoiseButtonDefaults.LoadingContentSpacing))
        Text(label, modifier = Modifier.align(Alignment.CenterVertically))
    }
}

/** Exact Material medium-button metrics; a task button matches a 56 dp single-line text field. */
object WhiteNoiseButtonDefaults {
    val TaskHeight = 56.dp
    val TaskContentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)
    val LoadingIndicatorSize = 20.dp
    val LoadingContentSpacing = 8.dp

    /** Filled button colours: AMOLED keeps the surface with an outline, loading keeps the filled look. */
    @Composable
    internal fun colors(loading: Boolean) =
        if (isAmoledSurfaceTheme()) {
            ButtonDefaults.outlinedButtonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = MaterialTheme.colorScheme.surface,
                disabledContentColor =
                    MaterialTheme.colorScheme.onSurface.copy(alpha = if (loading) 1f else DISABLED_CONTENT_ALPHA),
            )
        } else if (loading) {
            ButtonDefaults.buttonColors(
                disabledContainerColor = MaterialTheme.colorScheme.primary,
                disabledContentColor = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            ButtonDefaults.buttonColors()
        }

    /** Destructive button colours: AMOLED keeps the black surface with error text behind an error outline. */
    @Composable
    internal fun destructiveColors(): ButtonColors {
        val scheme = MaterialTheme.colorScheme
        return if (isAmoledSurfaceTheme()) {
            ButtonDefaults.outlinedButtonColors(
                containerColor = scheme.surface,
                contentColor = scheme.error,
                disabledContainerColor = scheme.surface,
                disabledContentColor = scheme.error.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        } else {
            ButtonDefaults.buttonColors(
                containerColor = scheme.error,
                contentColor = scheme.onError,
            )
        }
    }

    /** One-pixel error outline for destructive buttons on AMOLED; null elsewhere so the error fill stands alone. */
    @Composable
    internal fun destructiveBorder(enabled: Boolean = true): BorderStroke? =
        if (isAmoledSurfaceTheme()) {
            BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 1f else DISABLED_CONTENT_ALPHA),
            )
        } else {
            null
        }
}

/** Secondary task button with the same 56 dp metrics and the same optional in-progress state. */
@Composable
fun WhiteNoiseOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    loadingLabel: String? = null,
    border: BorderStroke = ButtonDefaults.outlinedButtonBorder(enabled || loading),
    colors: ButtonColors? = null,
    content: @Composable RowScope.() -> Unit,
) {
    require(!loading || !loadingLabel.isNullOrBlank()) { "A loading button needs a visible progress label." }
    val resolvedColors =
        colors ?: if (loading) {
            ButtonDefaults.outlinedButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurface)
        } else {
            ButtonDefaults.outlinedButtonColors()
        }
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = WhiteNoiseButtonDefaults.TaskHeight).announcedProgress(loading),
        enabled = enabled && !loading,
        colors = resolvedColors,
        border = border,
        contentPadding = WhiteNoiseButtonDefaults.TaskContentPadding,
    ) {
        if (loading) LoadingContent(checkNotNull(loadingLabel)) else content()
    }
}

/** Tonal task button with the same 56 dp metrics and the AMOLED outline. */
@Composable
fun WhiteNoiseFilledTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = WhiteNoiseButtonDefaults.TaskHeight),
        enabled = enabled,
        border = amoledOutlineBorder(enabled),
        contentPadding = WhiteNoiseButtonDefaults.TaskContentPadding,
        content = content,
    )
}

/** A primary or destructive action with Material's compact metrics and the shared AMOLED outline. */
@Composable
internal fun WhiteNoiseCompactButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    shape: Shape = ButtonDefaults.shape,
    colors: ButtonColors =
        if (destructive) {
            WhiteNoiseButtonDefaults.destructiveColors()
        } else {
            WhiteNoiseButtonDefaults.colors(loading = false)
        },
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        border = if (destructive) WhiteNoiseButtonDefaults.destructiveBorder(enabled) else amoledOutlineBorder(enabled),
        content = content,
    )
}

/** A primary icon action that uses an outline and opaque surface on AMOLED. */
@Composable
internal fun WhiteNoiseFilledIconButton(
    onClick: () -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: IconButtonColors = IconButtonDefaults.filledIconButtonColors(),
    content: @Composable () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    if (isAmoledSurfaceTheme()) {
        OutlinedIconButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shape = shape,
            colors =
                IconButtonDefaults.outlinedIconButtonColors(
                    containerColor = scheme.surface,
                    contentColor = scheme.onSurface,
                    disabledContainerColor = scheme.surface,
                    disabledContentColor = scheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
                ),
            border = amoledOutlineBorder(enabled),
            content = content,
        )
    } else {
        FilledIconButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shape = shape,
            colors = colors,
            content = content,
        )
    }
}

/** Muted secondary outline on AMOLED so secondary buttons step back behind a full-white primary outline. */
@Composable
internal fun amoledSecondaryOutlineBorder(enabled: Boolean = true): BorderStroke =
    if (isAmoledSurfaceTheme()) {
        val alpha = if (enabled) AMOLED_SECONDARY_OUTLINE_ALPHA else DISABLED_CONTENT_ALPHA
        BorderStroke(1.dp, Color.White.copy(alpha = alpha))
    } else {
        ButtonDefaults.outlinedButtonBorder(enabled)
    }

/** Subdued content color for secondary outlined buttons on AMOLED; null elsewhere so defaults apply. */
@Composable
internal fun amoledSecondaryOutlinedButtonColors(loading: Boolean = false): ButtonColors? =
    if (isAmoledSurfaceTheme()) {
        val contentColor = Color.White.copy(alpha = AMOLED_SECONDARY_CONTENT_ALPHA)
        ButtonDefaults.outlinedButtonColors(
            contentColor = contentColor,
            disabledContentColor =
                if (loading) contentColor else Color.White.copy(alpha = DISABLED_CONTENT_ALPHA),
        )
    } else {
        null
    }
