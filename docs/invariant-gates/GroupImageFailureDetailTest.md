# GroupImageFailureDetailTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/group/GroupImageFailureDetailTest.kt)

## Invariant

Only explicit native upload-safety categories receive destination-refused guidance; unknown media-reference failures retain generic failure handling.

## Owning primitive or boundary

`ui/group/GroupAvatarUploadAttempt.kt` diagnostic classification
