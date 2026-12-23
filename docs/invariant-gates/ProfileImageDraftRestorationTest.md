# ProfileImageDraftRestorationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/profile/ProfileImageDraftRestorationTest.kt)

## Invariant

Restored image drafts preserve authored uploads while refreshing untouched native image fields; acknowledged saves and explicit resets update the image baseline.

## Owning primitive or boundary

`ui/profile/ProfileEditScreen.kt` image draft saver and refresh merge
