package dev.ipf.whitenoise.android.media

/**
 * Chooses which decoder may see chat attachment bytes, from [admitAnimationSource]
 * alone:
 *
 *  - [AnimationSourceAdmission.Refused]: neither decoder runs, so the caller shows
 *    its existing failed placeholder. A refused animation never falls back to a
 *    sampled still, because that would hand the same bytes to a native codec.
 *  - [AnimationSourceAdmission.Admitted]: the native animated decoder runs first;
 *    if it fails, the sampled still decoder may show the first frame of the already
 *    admitted canvas.
 *  - [AnimationSourceAdmission.NotAnimation]: only the existing sampled still path runs.
 */
internal fun <T : Any> decodeAdmittedAttachmentImage(
    bytes: ByteArray,
    decodeAnimated: () -> T?,
    decodeStill: () -> T?,
    admission: AnimationSourceAdmission = admitAnimationSource(bytes),
): T? =
    when (admission) {
        is AnimationSourceAdmission.Refused -> null
        is AnimationSourceAdmission.Admitted -> decodeAnimated() ?: decodeStill()
        AnimationSourceAdmission.NotAnimation -> decodeStill()
    }

/**
 * Native animated-decoder chokepoint: [decode] runs only for an admitted GIF or
 * animated WebP. Refused, still and non-GIF/WebP sources return null without
 * reaching the codec, whichever caller or advertised MIME type requested them.
 */
internal fun <T : Any> decodeAdmittedNativeAnimation(
    bytes: ByteArray,
    admission: AnimationSourceAdmission = admitAnimationSource(bytes),
    decode: () -> T?,
): T? = if (admission is AnimationSourceAdmission.Admitted) decode() else null

/**
 * Native animated-decoder chokepoint for explicit fullscreen playback of a received GIF attachment
 * within [MAX_VIEWER_GIF_WORK_PIXELS]. Refused and non-GIF inputs never reach [decode].
 */
internal fun <T : Any> decodeAdmittedViewerGifAnimation(
    bytes: ByteArray,
    admission: AnimationSourceAdmission = admitViewerGifAnimationSource(bytes),
    decode: () -> T?,
): T? =
    if (admission is AnimationSourceAdmission.Admitted && admission.kind == AnimationSourceKind.Gif) {
        decode()
    } else {
        null
    }
