package dev.ipf.whitenoise.android.diagnostics

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.BuildConfig

/** Geometry-only log for the disposable viewport replay. */
internal object ChatViewportProbe {
    private const val TAG = "WNViewportReplay"
    private val last = mutableMapOf<String, String>()

    fun active(): Boolean = BuildConfig.APPLICATION_ID == "dev.ipf.whitenoise.android.maestrolab"

    fun record(
        kind: String,
        always: Boolean = false,
        geometry: () -> String,
    ) {
        if (!active()) return
        val value = Snapshot.withoutReadObservation(geometry)
        if (!always && last.put(kind, value) == value) return
        Log.i(TAG, "${SystemClock.elapsedRealtime()} $kind $value")
    }
}
