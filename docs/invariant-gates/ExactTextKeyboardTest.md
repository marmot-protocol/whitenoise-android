# ExactTextKeyboardTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/common/ExactTextKeyboardTest.kt)

## Invariant

Fields for keys, links, relay addresses, and hex colours keep keyboard autocorrect and capitalisation off. Setting the keyboard type alone is not enough, because Compose leaves autocorrect on for the Uri keyboard too. Every place that asks for the Uri keyboard must turn autocorrect off. Ordinary text fields such as names and messages keep autocorrect on.

## Owning primitive or boundary

`ExactTextKeyboard` in `ui/common/ExactTextKeyboard.kt`
