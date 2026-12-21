@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.icu.text.ListFormatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.net.URI
import java.util.Locale

private const val MAX_NAMED_HOSTS = 3

/** Extracts normalized, sanitized unique HTTP(S) image hosts without Uri.parse authority differentials. */
internal fun emojiSetImageHosts(set: EmojiSetFfi): List<String> =
    (listOfNotNull(set.imageUrl) + set.emoji.map { it.url })
        .mapNotNull { rawUrl ->
            val parsed = parsedOpenableMarkdownLink(rawUrl) ?: return@mapNotNull null
            val host = runCatching { URI(parsed.destination).host }.getOrNull() ?: return@mapNotNull null
            ProfileSanitizer
                .displayName(host)
                ?.lowercase(Locale.ROOT)
                ?.trimEnd('.')
                ?.takeIf(String::isNotEmpty)
        }.distinct()

/** Names the image hosts, so the user knows who would see their IP address before any image loads. */
@Composable
internal fun EmojiSetHostDisclosure(set: EmojiSetFfi) {
    val hosts = remember(set) { emojiSetImageHosts(set) }
    val locale =
        LocalConfiguration.current.locales.let { locales ->
            if (!locales.isEmpty) locales[0] else Locale.getDefault()
        }
    val text =
        if (hosts.isEmpty()) {
            stringResource(R.string.emoji_sets_image_hosts_unknown)
        } else {
            val shown = hosts.take(MAX_NAMED_HOSTS)
            val more = hosts.size - shown.size
            val names =
                if (more > 0) shown + pluralStringResource(R.plurals.emoji_sets_more_hosts, more, more) else shown
            val formattedHosts = ListFormatter.getInstance(locale).format(names)
            pluralStringResource(R.plurals.emoji_sets_image_hosts, hosts.size, formattedHosts)
        }
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
