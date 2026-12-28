# SelectedPhotoHistoryTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SelectedPhotoHistoryTest.kt)

## Invariant

Checking a loaded photo or document reads one native version and no attachment pages. Missing slots and a replaced baseline use current history. A removal during projection is detected and closing the owner releases the outstanding version without returning stale results.

## Owning primitive or boundary

`ui/medialibrary/GroupAttachmentPager.kt` `projectSlots` and `ui/medialibrary/AttachmentHistoryPager.kt` `projectLoadedSlots`
