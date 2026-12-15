package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.PUBLIC_KEY_REVEAL_DURATION_MILLIS
import dev.ipf.whitenoise.android.ui.common.PUBLIC_KEY_REVEAL_START_ALPHA
import dev.ipf.whitenoise.android.ui.common.PublicKeyCopyText
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Reveal the key and its measured height together. A restored key starts fully expanded. */
@Composable
@Suppress("FunctionNaming")
internal fun SettingsExpandedProfileKey(
    npub: String,
    expanded: Boolean,
) {
    val content: @Composable () -> Unit = {
        val style = MaterialTheme.typography.bodySmall
        PublicKeyCopyText(
            publicKeyDisplayGroups(npub).joinToString(" "),
            npub,
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .padding(bottom = WhiteNoiseSpacing.Related),
            style = style.copy(fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = Int.MAX_VALUE,
            enabled = expanded,
            keyboardFocusable = true,
        )
    }
    if (!rememberSystemAnimationsEnabled()) {
        if (expanded) content()
        return
    }
    key(npub) {
        AnimatedVisibility(
            visible = expanded,
            modifier = if (expanded) Modifier else Modifier.clearAndSetSemantics {},
            enter =
                expandVertically(tween(PUBLIC_KEY_REVEAL_DURATION_MILLIS), expandFrom = Alignment.Top) +
                    fadeIn(tween(PUBLIC_KEY_REVEAL_DURATION_MILLIS), initialAlpha = PUBLIC_KEY_REVEAL_START_ALPHA),
            exit =
                shrinkVertically(tween(PUBLIC_KEY_REVEAL_DURATION_MILLIS), shrinkTowards = Alignment.Top) +
                    fadeOut(tween(PUBLIC_KEY_REVEAL_DURATION_MILLIS)),
        ) { content() }
    }
}

/** QR glyph and chevron that announce the profile row as the way to Share & Connect. */
@Composable
@Suppress("FunctionNaming")
internal fun SettingsProfileTrailing() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_settings_qr_code_2),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
