package dev.ipf.whitenoise.android.core

import android.content.Context
import android.util.Log
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise

/**
 * Pays the one-time native library cost off the main thread before the first
 * [MarmotClient] is constructed: `System.loadLibrary` of the MarmotKit library,
 * JNA proxy creation and the UniFFI contract/checksum verification.
 *
 * [MarmotAndroid.initialize] loads the library and initializes the NDK context
 * once (the native side is guarded by a `OnceLock`, so a racing or repeated call
 * from [MarmotClient] blocks until the first finishes, then returns).
 * [marmotDeploymentWhiteNoise] is a pure, side-effect-free top-level FFI call
 * whose only job here is to force the lazy `UniffiLib.INSTANCE`.
 *
 * This never constructs Marmot, opens storage or touches keyring state. A
 * failure is logged and left for [MarmotClient] to report on its own path.
 */
@Suppress("TooGenericExceptionCaught")
internal fun prewarmNativeLibrary(context: Context) {
    try {
        MarmotAndroid.initialize(context.applicationContext)
        marmotDeploymentWhiteNoise()
    } catch (error: Throwable) {
        Log.w("NativePrewarm", "native prewarm skipped: ${error::class.java.simpleName}")
    }
}
