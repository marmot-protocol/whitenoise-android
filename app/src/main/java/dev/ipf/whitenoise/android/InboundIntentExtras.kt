package dev.ipf.whitenoise.android

import android.content.Intent

/**
 * The [intent], or null when its extras cannot be unparcelled. Another app can put a Parcelable this app cannot load
 * into an exported launch; reading any extra of such an intent throws, so the Activity routes it as no intent and
 * keeps its current screen.
 */
internal fun readableInboundIntent(intent: Intent?): Intent? =
    try {
        intent?.also { it.extras?.size() }
    } catch (_: RuntimeException) {
        null
    }
