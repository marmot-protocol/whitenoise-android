# SharedAttachmentCategoryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedAttachmentCategoryCoverageTest.kt)

## Invariant

An unchanged Chat Details refresh checks one version and reads no attachment pages. Attachment changes and empty history refresh the category list. A scan that sees a change during its terminal check retries with a fresh version. A stop and restart between Compose frames closes the old version and scans again. The shared-media grid releases its pager at every stop. It restores the same tile and offset when new arrivals shift the previous tail, and omits attachments removed while stopped.

## Owning primitive or boundary

`state/NativeAttachmentHistory.kt`, `ui/medialibrary/GroupAttachmentLibrary.kt`
