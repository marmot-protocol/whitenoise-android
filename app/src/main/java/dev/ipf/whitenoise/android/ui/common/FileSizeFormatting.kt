package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import dev.ipf.whitenoise.android.R

/**
 * A stored file's size in the UI locale's short form, such as "1.2 GB", written by Android's own size formatter so a
 * file reads the same in chat as in Manage storage: the same unit steps (up a unit above 900) and the same digits. An
 * unknown, negative size reads as zero. The label is isolated so its number and unit keep their order inside text of
 * either direction.
 */
internal fun formatFileSize(
    context: Context,
    bytes: Long,
): String = "\u2068${Formatter.formatShortFileSize(context, bytes.coerceAtLeast(0))}\u2069"

/** An exact byte count in the UI locale's plural form, such as "1 byte" or "1024 bytes". */
@Composable
internal fun byteCountText(bytes: Long): String {
    val quantity = pluralQuantity(bytes)
    return pluralStringResource(R.plurals.bytes_count, quantity, bytes)
}

/** [count] as a plural-rule quantity, capped at the largest [Int] since plural resources take an [Int]. */
internal fun pluralQuantity(count: Long): Int = count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
