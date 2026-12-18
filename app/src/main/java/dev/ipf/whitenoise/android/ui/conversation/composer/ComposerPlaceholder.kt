package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R

private const val COMPOSER_PLACEHOLDER_FADE_MILLIS = 150

/** The empty composer's hint when the chat has a better one than the usual "Message", such as how to ask an agent. */
internal val LocalComposerPlaceholder = compositionLocalOf<String?> { null }

/** The hint the empty composer shows. */
@Composable
@ReadOnlyComposable
internal fun composerPlaceholder(): String = LocalComposerPlaceholder.current ?: stringResource(R.string.message)

/** Fade in after the last draft clears the editor. Hide immediately on the first new character. */
@Composable
internal fun composerPlaceholderAlpha(shown: Boolean): State<Float> =
    animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = if (shown) tween(COMPOSER_PLACEHOLDER_FADE_MILLIS) else snap(),
        label = "composer placeholder",
    )
