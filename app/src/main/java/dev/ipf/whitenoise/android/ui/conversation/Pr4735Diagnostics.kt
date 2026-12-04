package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock

internal fun pr4735Log(message: String) {
    android.util.Log.w("PR4735", "${SystemClock.uptimeMillis()} $message")
}
