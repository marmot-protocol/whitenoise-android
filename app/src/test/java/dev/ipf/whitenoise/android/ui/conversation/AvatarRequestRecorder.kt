package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.util.concurrent.CopyOnWriteArrayList

/** Intercept the two real binding methods while keeping the fixture's byte store and block list. */
internal class AvatarRequestRecorder(
    state: WhiteNoiseAppState,
) {
    val passive = CopyOnWriteArrayList<Pair<String, List<String>>>()
    val taps = CopyOnWriteArrayList<Pair<String, List<String>>>()

    @Volatile var reply: AvatarAssetFfi? = null

    @Volatile var beforeReply: suspend () -> Unit = {}

    init {
        val runtime = checkNotNull(state.captureHostPerformanceRuntimeOwner()).runtime
        val recording =
            object : MarmotInterface by runtime.marmot {
                override suspend fun requestAvatarAssets(
                    accountRef: String,
                    targets: List<String>,
                ): List<AvatarAssetFfi> {
                    passive += accountRef to targets
                    return emptyList()
                }

                override suspend fun requestExplicitAvatarAssets(
                    accountRef: String,
                    targets: List<String>,
                ): List<AvatarAssetFfi> {
                    taps += accountRef to targets
                    beforeReply()
                    return listOfNotNull(reply)
                }
            }
        WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply {
            isAccessible = true
            set(state, runtime.copy(marmot = recording))
        }
    }
}
