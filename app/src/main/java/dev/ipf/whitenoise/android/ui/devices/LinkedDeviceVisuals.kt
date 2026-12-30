@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.LinkedDeviceRow
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.util.Locale

internal const val DEVICE_DETAIL_HERO_TAG = "device_detail.hero"

/**
 * The glyph for a device. A device's app writes its own platform name into the roster and many write none, this
 * app among them, so every device is drawn as the single handheld device unless the name is a computer's system.
 * No contract lists these names, so an unlisted computer is drawn as a handheld device, never the reverse.
 */
@DrawableRes
internal fun linkedDeviceIcon(platform: String): Int =
    when (platform.trim().lowercase(Locale.ROOT)) {
        "macos" -> R.drawable.ic_device_laptop
        "linux", "windows", "desktop" -> R.drawable.ic_device_desktop
        else -> R.drawable.ic_device
    }

/**
 * Compact single-line metadata header below the device page's top bar, showing the facts MDK reports for [device]
 * separated by middle dots. Holding it, or its Explain action, says what the facts mean.
 */
@Composable
internal fun LinkedDeviceMetadataHeader(
    device: LinkedDeviceRow,
    name: String,
    modifier: Modifier = Modifier,
) {
    val summary = linkedDeviceSummary(device).joinToString(" · ")
    if (summary.isEmpty()) return
    Text(
        text = summary,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceXs)
                .explainOnLongPress(name, R.string.explanation_linked_device_row)
                .semantics(mergeDescendants = true) {}
                .testTag(DEVICE_DETAIL_HERO_TAG),
    )
}
