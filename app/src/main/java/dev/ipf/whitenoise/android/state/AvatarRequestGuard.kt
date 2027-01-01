package dev.ipf.whitenoise.android.state

import androidx.annotation.MainThread
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Full retained rows belong to Main. Only the owner check is safe to repeat on the native worker. */
internal class AvatarRequestGuard(
    val ownsRequest: () -> Boolean,
    private val mayLoad: () -> Boolean,
) : () -> Boolean {
    @MainThread
    override fun invoke(): Boolean = ownsRequest() && mayLoad()

    suspend fun checkOnMain(): Boolean = withContext(Dispatchers.Main.immediate) { invoke() }
}

/** The button, the queued call and its reply all require the same live owner. Teardown can precede a runtime change. */
internal fun WhiteNoiseAppState.avatarRequestGuard(
    account: String,
    owner: HostPerformanceRuntimeOwner,
    lifetime: Long,
    mayLoad: () -> Boolean,
): AvatarRequestGuard =
    AvatarRequestGuard(
        ownsRequest = {
            !signOutInProgress &&
                !wipeInProgress &&
                activeAccountRef == account &&
                ownsHostPerformanceRuntimeOwner(owner) &&
                AvatarImageLoader.currentCacheLifetime() == lifetime &&
                !appLock.coversApp
        },
        mayLoad = mayLoad,
    )

/** Only a deliberate tap can submit this single opaque target. Never apply a late or mismatched reply. */
internal suspend fun WhiteNoiseAppState.requestHeldAvatar(
    account: String,
    held: AvatarAssetFfi,
    owner: HostPerformanceRuntimeOwner,
    current: AvatarRequestGuard,
): AvatarAssetFfi? {
    val result =
        runCatchingCancellable {
            marmotIo {
                if (this === owner.runtime.marmot && current.checkOnMain() && current.ownsRequest()) {
                    requestExplicitAvatarAssets(account, listOf(held.target)).singleOrNull()
                } else {
                    null
                }
            }
        }.getOrNull()
    return result?.takeIf { it.target == held.target && it.isRenderable() && current.checkOnMain() }?.copy()
}
