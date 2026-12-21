package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.state.MarmotDispatchers
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Loads White Noise's deployment default encrypted-media Blossom server URLs from MDK off the main thread.
 * Returns an empty list if loading fails or the native library is unavailable (such as in JVM tests).
 */
internal suspend fun defaultGroupMediaServers(
    dispatcher: CoroutineDispatcher = MarmotDispatchers.marmotIo,
    loader: () -> List<String> = { marmotDeploymentWhiteNoise().newGroupMediaEndpoints },
): List<String> =
    withContext(dispatcher) {
        runCatchingCancellable { loader() }.getOrDefault(emptyList())
    }
