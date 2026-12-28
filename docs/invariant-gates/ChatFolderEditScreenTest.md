# ChatFolderEditScreenTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/settings/ChatFolderEditScreenTest.kt)

## Invariant

An existing folder's autosave stores a smart rule only when the exact draft being committed passes rule validation or is the payload already stored, including an edit made just before Back or disposal; otherwise the stored rule is kept.

## Owning primitive or boundary

`ui/settings/ChatFolderEditScreen.kt` `autosave` and `ui/settings/ChatFolderEditParts.kt` `autosavedOver`
