# ComposerMentionLayoutTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerMentionLayoutTest.kt)

## Invariant

Suggestions cannot shrink the editor or Send controls; constrained members remain scrollable and insert canonical mentions with retained focus.

## Owning primitive or boundary

`ComposerContentLayout` / `ComposerBar`
