package dev.ipf.whitenoise.android

import android.content.Intent

/**
 * The [intent], or null when its extras bundle cannot be unparcelled. Another app can put a Parcelable this app cannot
 * load into an exported launch. Below API 33 reading any extra of such an intent throws, so the Activity routes it as
 * no intent and keeps its current screen. From API 33 the platform decodes each Parcelable value only when it is read,
 * so a reader of such a value, like [dev.ipf.whitenoise.android.share.parseShareIntent], guards that read itself.
 */
internal fun readableInboundIntent(intent: Intent?): Intent? =
    try {
        intent?.also { it.extras?.size() }
    } catch (_: RuntimeException) {
        null
    }
