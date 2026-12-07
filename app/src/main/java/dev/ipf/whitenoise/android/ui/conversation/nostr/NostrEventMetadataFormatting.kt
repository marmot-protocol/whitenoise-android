package dev.ipf.whitenoise.android.ui.conversation.nostr

internal fun String.asDurationLabel(): String? {
    val seconds = toLongOrNull()?.takeIf { it in 0..MAX_DURATION_SECONDS } ?: return null
    val minutes = seconds / SECONDS_PER_MINUTE
    val remainder = seconds % SECONDS_PER_MINUTE
    return if (minutes == 0L) "${remainder}s" else "$minutes:${remainder.toString().padStart(2, '0')}"
}

/** A file event's size tag as a byte count, or null when it is not a whole number from 0 to 16 GiB. */
internal fun String.asByteCount(): Long? = toLongOrNull()?.takeIf { it in 0..MAX_FILE_BYTES }

private const val SECONDS_PER_MINUTE = 60L
private const val BYTES_PER_KIBIBYTE = 1_024L
private const val MAX_DURATION_SECONDS = 7 * 24 * SECONDS_PER_MINUTE * SECONDS_PER_MINUTE
private const val MAX_FILE_BYTES = 16L * BYTES_PER_KIBIBYTE * BYTES_PER_KIBIBYTE * BYTES_PER_KIBIBYTE
