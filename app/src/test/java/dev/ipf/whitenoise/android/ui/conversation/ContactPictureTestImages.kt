package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ConversationIdentityFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import java.io.ByteArrayOutputStream

/** A lossless single-colour picture. */
internal fun contactPicturePng(color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

/** Supplies the next stored revision through the native byte reader, with no decoded image in memory. */
internal fun MediaDownloadIntegrationFixture.storedReply(
    held: AvatarAssetFfi,
    color: Int,
): AvatarAssetFfi {
    val png = contactPicturePng(color)
    onReadAvatarAssets = { references ->
        val reference = references.single()
        val size = png.size.toULong()
        val status = AvatarAvailabilityFfi.READY
        val payload = AvatarBytesFfi(reference, status, 2uL, size, false, png, "image/png", 64u, 64u)
        listOf(payload)
    }
    return held.copy(
        availability = AvatarAvailabilityFfi.READY,
        acquisition = AvatarAcquisitionStateFfi.IDLE,
        reference = "retained-photo",
        contentRevision = 2uL,
        byteCount = png.size.toULong(),
    )
}

/** Refresh the existing window so the sender picture must react without a navigation or a new controller. */
internal fun installTeamPicture(
    controller: ConversationController,
    asset: AvatarAssetFfi,
) {
    val identity =
        ConversationIdentityFfi(
            accountIdHex = SENDER_HEX,
            displayName = "Mallory",
            avatar = SelectedAvatarFfi.RemoteImage(SENDER_PICTURE_URL, "picture-key"),
            hasCachedProfile = true,
            avatarAsset = asset,
        )
    val frame = MarmotWindowTestFakes.conversationFrame("Team")
    controller.window.install(frame.copy(identities = mapOf(SENDER_HEX to identity)))
}
