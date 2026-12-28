# ComposerPersistentPasteButtonTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ComposerPersistentPasteButtonTest.kt)

## Invariant

A system Paste fallback applies to the editor that requested it. A late callback from the composer or Plus menu leaves a replacement account or draft untouched.

## Owning primitive or boundary

`ComposerPill`, `ComposerConfiguredAction` and `rememberSystemPasteGuard`
