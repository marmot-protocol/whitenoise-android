package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi

/** Models the required verification for a confirmed photo. */
internal fun verifiedTestPhoto() =
    AttachmentVerificationFfi(
        AttachmentKindFfi.PNG,
        "image/png",
        AttachmentDeclaredMatchFfi.MATCHES,
        AttachmentOpenClassFfi.MEDIA,
        "photo.png",
    )

/** Provides a verified text document to the forwarding harness. */
internal fun verifiedTestText(fileName: String) =
    AttachmentVerificationFfi(
        AttachmentKindFfi.PLAIN_TEXT,
        "text/plain",
        AttachmentDeclaredMatchFfi.MATCHES,
        AttachmentOpenClassFfi.DOCUMENT,
        fileName,
    )

/** Unavailable assets carry neither a native reference nor a verification result. */
internal fun localAssetFixture(
    reference: String?,
    byteCount: ULong,
    verification: AttachmentVerificationFfi? = reference?.let { verifiedTestPhoto() },
) = AttachmentLocalAssetFfi(reference, byteCount, verification)
