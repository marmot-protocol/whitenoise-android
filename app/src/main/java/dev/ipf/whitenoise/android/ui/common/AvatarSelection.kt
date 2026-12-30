package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.currentGroupAvatarItem
import dev.ipf.whitenoise.android.state.headerRemoteAvatarFetchBlocked
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.state.requestHeldAvatar
import kotlinx.coroutines.launch

/** The visible selection and, only while policy holds it, a separate action for the picture button. */
internal data class AvatarSelection(
    val asset: AvatarAssetFfi?,
    val load: (() -> Unit)? = null,
)

/**
 * The native call acknowledges demand without waiting for HTTP. A ready reply can draw immediately.
 * Otherwise the existing chat or identity subscription supplies the new revision. Approval lives only in MDK.
 */
@Composable
internal fun rememberAvatarSelection(
    appState: WhiteNoiseAppState,
    account: String?,
    asset: AvatarAssetFfi?,
    mayLoad: () -> Boolean,
): AvatarSelection {
    if (account == null) return AvatarSelection(asset)
    val held = asset?.takeIf { it.canRequestExplicitly() }?.copy() ?: return AvatarSelection(asset)
    val owner = appState.captureHostPerformanceRuntimeOwner() ?: return AvatarSelection(asset)
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val current = {
        appState.activeAccountRef == account &&
            appState.ownsHostPerformanceRuntimeOwner(owner) &&
            AvatarImageLoader.currentCacheLifetime() == lifetime &&
            !appState.appLock.coversApp &&
            mayLoad()
    }
    if (!current()) return AvatarSelection(asset)
    return key(appState, owner.generation, account, held, lifetime) {
        rememberPictureButton(held, current) { appState.requestHeldAvatar(account, held, owner, current) }
    }
}

/** Ignore repeated clicks until the command returns. Disposing the selection cancels its pending job. */
@Composable
private fun rememberPictureButton(
    held: AvatarAssetFfi,
    current: () -> Boolean,
    request: suspend () -> AvatarAssetFfi?,
): AvatarSelection {
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf<AvatarAssetFfi?>(null) }
    var requesting by remember { mutableStateOf(false) }
    if (ready != null || requesting) return AvatarSelection(ready ?: held)
    return AvatarSelection(held) {
        if (!requesting && ready == null && current()) {
            requesting = true
            scope.launch {
                try {
                    ready = request()
                } finally {
                    requesting = false
                }
            }
        }
    }
}

/** A policy hold is distinct from a block, a failed transfer and a pending acquisition. */
private fun AvatarAssetFfi.canRequestExplicitly(): Boolean =
    target.isNotBlank() &&
        availability == AvatarAvailabilityFfi.MISSING &&
        acquisition == AvatarAcquisitionStateFfi.HELD_FOR_POLICY

/** Details can load only the same remote picture that this live chat is still presenting. */
@Composable
internal fun rememberChatAvatarSelection(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    asset: AvatarAssetFfi?,
    peer: String?,
    remote: SelectedAvatarFfi.RemoteImage?,
): AvatarSelection {
    val account = controller.boundAccountRef
    val group = controller.group.groupIdHex
    val permission = rememberChatPictures(appState, account, group)
    return rememberAvatarSelection(appState, account, asset) {
        val selected =
            controller.window.header?.selected ?: appState.currentGroupAvatarItem(account, group)?.selectedPresentation
        remote != null &&
            selected?.avatar == remote &&
            controller.group.groupIdHex == group &&
            !controller.controllerCleared &&
            !controller.headerRemoteAvatarFetchBlocked(peer) &&
            permission.allows(null) &&
            conversationGroupAvatarAsset(appState, controller) == asset &&
            peer?.let { appState.privateContactAvatarSource(it, account) } == null
    }
}
