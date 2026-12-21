package dev.ipf.whitenoise.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.theme.Dimens

private val LocalMarkdownDisclosurePrefix = staticCompositionLocalOf { "" }

/** Keeps disclosure expansion local to its content, honoring the native open state and active TTS targets. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun MarkdownDetailsScaffold(
    ctx: MarkdownBodyContext,
    path: String,
    summary: String?,
    initiallyExpanded: Boolean = false,
    summaryInlineText: AnnotatedString? = null,
    summaryLeafId: String? = null,
    activeLeafPrefixes: List<String> = emptyList(),
    content: @Composable () -> Unit,
) {
    val highlightResolver = LocalTtsLeafHighlightResolver.current
    val activeInDetails =
        remember(highlightResolver, activeLeafPrefixes) {
            (highlightResolver as? TtsActiveLeafPrefixMatcher)?.hasActiveLeafUnder(activeLeafPrefixes) == true
        }
    val statePath = LocalMarkdownDisclosurePrefix.current + path
    val childPrefix = "$statePath|"
    val expansion = ctx.disclosureExpansion
    val expanded = expansion[statePath] ?: (initiallyExpanded || activeInDetails)
    LaunchedEffect(expansion, statePath, activeInDetails) {
        if (activeInDetails) expansion[statePath] = true
    }
    val summaryText = summary?.let { markdownSafeDisplayText(it) } ?: stringResource(R.string.details)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .clickable { expansion[statePath] = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DisclosureChevron(expanded)
            Spacer(Modifier.width(Dimens.spaceXs))
            if (summaryLeafId != null) {
                MarkdownBodyText(
                    leafId = summaryLeafId,
                    text = summaryInlineText ?: AnnotatedString(summaryText),
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                )
            } else {
                Text(
                    summaryText,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (activeInDetails) EnterTransition.None else expandVertically(),
            exit = shrinkVertically(),
        ) {
            DisposableEffect(expansion, statePath) {
                onDispose {
                    // Closing this disclosure resets its children after the exit animation.
                    // Pruning the open subtree from a collapsed message keeps their choices.
                    if (expansion[statePath] == false) {
                        expansion.keys.removeAll { it.startsWith(childPrefix) }
                    }
                }
            }
            CompositionLocalProvider(LocalMarkdownDisclosurePrefix provides childPrefix, content = content)
        }
    }
}
