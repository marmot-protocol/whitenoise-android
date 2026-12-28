# ComposerEmojiPaneEditingLayoutCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerEmojiPaneEditingLayoutCoverageTest.kt)

## Invariant

Replacing the keyboard with the emoji pane keeps a focused empty composer in its editing layout; the cleared editor focus never folds it to the resting row.

## Owning primitive or boundary

`ComposerBar` `forceEditingLayout`
