# ComposerToolbarDictationTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerToolbarDictationTest.kt)

## Invariant

Pinned and overflow emoji edit the current draft during dictation. Switching chats or accounts closes the picker mid-gesture and cancels a Plus action still waiting to open it.

## Owning primitive or boundary

`ComposerDraftOverlays` and `ComposerBar`
