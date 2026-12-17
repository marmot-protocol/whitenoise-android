package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.whitenoise.android.core.ProfileSanitizer

internal fun String.safeField(): String = sanitizedText().takeCodePoints(MAX_FIELD_CODE_POINTS)

internal fun String.safeExcerpt(): String = sanitizedText().takeCodePoints(MAX_EXCERPT_CODE_POINTS)

internal fun String.safeReaderBody(preserveWhitespace: Boolean = false): String {
    val sanitized = ProfileSanitizer.stripUnsafeDisplayText(this)
    return (if (preserveWhitespace) sanitized else sanitized.trim()).takeCodePoints(MAX_READER_BODY_CODE_POINTS)
}

private fun String.sanitizedText(): String = ProfileSanitizer.stripUnsafeDisplayText(this).trim()

private fun String.takeCodePoints(maxCodePoints: Int): String = ProfileSanitizer.safeTake(this, maxCodePoints)

private const val MAX_FIELD_CODE_POINTS = 160
private const val MAX_EXCERPT_CODE_POINTS = 420

// A complete relay frame is capped at 256K UTF-16 chars by NostrRelayQueryClient.
// The event body and tags together fit below this code-point display budget.
private const val MAX_READER_BODY_CODE_POINTS = 256 * 1_024
