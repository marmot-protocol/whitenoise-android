@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.icu.text.ListFormatter
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.util.Locale

private const val MAX_NAMED_HOSTS = 3

/** Names the image hosts, so the user knows who would see their IP address before any image loads. */
@Composable
internal fun EmojiSetHostDisclosure(set: EmojiSetFfi) {
    val hosts =
        remember(set) {
            (listOfNotNull(set.imageUrl) + set.emoji.map { it.url })
                .mapNotNull {
                    val host = Uri.parse(it).host?.trim()
                    host?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                }.distinct()
        }
    val text =
        if (hosts.isEmpty()) {
            stringResource(R.string.emoji_sets_image_hosts_unknown)
        } else {
            val shown = hosts.take(MAX_NAMED_HOSTS)
            val more = hosts.size - shown.size
            val names =
                if (more > 0) shown + pluralStringResource(R.plurals.emoji_sets_more_hosts, more, more) else shown
            val formattedHosts = ListFormatter.getInstance().format(names)
            pluralStringResource(R.plurals.emoji_sets_image_hosts, hosts.size, formattedHosts)
        }
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
