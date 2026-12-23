# ComposerSendingIdentityDismissCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/ComposerSendingIdentityDismissCoverageTest.kt)

## Invariant

The composer's "Sending as" confirmation dismisses through the shared keyboard-safe popup: a physical outside press, including a second tap on the avatar, closes it once without reaching the control beneath, and one overlay Back owner closes it before the IME.

## Owning primitive or boundary

`ui/conversation/composer/ComposerSendingIdentity.kt` and `ui/design/KeyboardSafePopup.kt`
