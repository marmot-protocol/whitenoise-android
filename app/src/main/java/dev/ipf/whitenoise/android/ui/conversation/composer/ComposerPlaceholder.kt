package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R

/** The empty composer's hint when the chat has a more useful one than the usual "Message", such as how to ask an agent. */
internal val LocalComposerPlaceholder = compositionLocalOf<String?> { null }

/** The hint the empty composer shows. */
@Composable
@ReadOnlyComposable
internal fun composerPlaceholder(): String = LocalComposerPlaceholder.current ?: stringResource(R.string.message)
