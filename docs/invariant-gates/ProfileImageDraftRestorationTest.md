# ProfileImageDraftRestorationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileImageDraftRestorationTest.kt)

## Invariant

Restored image drafts preserve authored picture and banner edits across App Lock and same-account process recreation. A different account starts from its own images. Acknowledged saves and explicit resets update the image baseline.

## Owning primitive or boundary

`ui/profile/ProfileImageDrafts.kt` saver and refresh merge
