# ForwardMenuHandoffTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/ForwardMenuHandoffTest.kt)

## Invariant

The production row retains its menu beneath a real forward picker without restoring composer/search IME; losing live media eligibility closes both surfaces, while a text snapshot survives live eligibility changes.

## Owning primitive or boundary

`ui/conversation/messages/MessageBubble.kt`
