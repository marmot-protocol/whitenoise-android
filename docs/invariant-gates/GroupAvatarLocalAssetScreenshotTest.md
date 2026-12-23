# GroupAvatarLocalAssetScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/GroupAvatarLocalAssetScreenshotTest.kt)

## Invariant

Warm durable group pixels recover an evicted encoded source through one bounded local read; wrong reference/revision, retired owner, oversized payloads and cancelled reads cannot become animation sources. Warm encoded and legacy paths do not acquire or download again.

## Owning primitive or boundary

`ui/common/GroupAvatarPresentation.kt` and existing retained local-avatar reader
