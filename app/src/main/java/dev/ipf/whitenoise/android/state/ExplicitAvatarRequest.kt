package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AvatarAssetFfi

/** Only a deliberate tap can submit this single opaque target. Never apply a late or mismatched reply. */
internal suspend fun WhiteNoiseAppState.requestHeldAvatar(
    account: String,
    held: AvatarAssetFfi,
    owner: HostPerformanceRuntimeOwner,
    current: () -> Boolean,
): AvatarAssetFfi? {
    val result =
        runCatchingCancellable {
            marmotIo {
                if (this === owner.runtime.marmot && current()) {
                    requestExplicitAvatarAssets(account, listOf(held.target)).singleOrNull()
                } else {
                    null
                }
            }
        }.getOrNull()
    return result?.takeIf { it.target == held.target && it.isRenderable() && current() }?.copy()
}
