# SilentPhotoProviderCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/media/sandbox/SilentPhotoProviderCoverageTest.kt)

## Invariant

A photo provider that does not open a file, or stops in the middle of it, costs only its own photo. Once that read is past its deadline the next one may start, whether or not the provider ever returns. At most four reads are inside providers at once: the running one and three that were given up.

## Owning primitive or boundary

`media/sandbox/ProviderAdmission.kt`, used by `MediaSourceAccess.withProviderDeadline`
