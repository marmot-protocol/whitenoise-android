# PublicJpegPreviewsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/PublicJpegPreviewsTest.kt)

## Invariant

Automatic public JPEG decoration requires explicit account consent, content-addressed HTTPS locators, bounded native transfer and verified static JPEG bytes; revoked queued work cannot call the transport, and started per-account consent opt-ins still persist when the caller leaves or cancels before IO completes (#5264).

## Owning primitive or boundary

`media/PublicJpegPreviews.kt`, `media/PerAccountConsentPreferences.kt` and the existing MDK image downloader
