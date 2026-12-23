# GroupEditGifUploadTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupEditGifUploadTest.kt)

## Invariant

Every device photo, still or animated, is uploaded to a public server only after the editor that picked it shows a public-upload confirmation and the same current admin confirms it; cancel, replacement, disposal or demotion uploads nothing and opens no crop.

## Owning primitive or boundary

`ui/group/GroupEditScreen.kt` `pickGroupImage` and `PendingPublicGroupPhoto`
