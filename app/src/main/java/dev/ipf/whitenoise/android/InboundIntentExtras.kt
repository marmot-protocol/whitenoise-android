package dev.ipf.whitenoise.android

import android.content.Intent

/**
 * The [intent], or null when any of its extras cannot be unparcelled. Another app can put a Parcelable this app cannot
 * load into an exported launch, and reading that extra throws. Below API 33 the first read of any extra decodes them
 * all; from API 33 each Parcelable decodes only when it is read. Decoding every value here, before routing reads any
 * extra, keeps both behaviours safe: an unreadable launch is routed as no intent and the current screen stays.
 */
internal fun readableInboundIntent(intent: Intent?): Intent? =
    try {
        intent?.also { launch ->
            val extras = launch.extras
            @Suppress("DEPRECATION") // Only the untyped read decodes a value whatever its class.
            extras?.keySet()?.forEach(extras::get)
        }
    } catch (_: RuntimeException) {
        null
    }
