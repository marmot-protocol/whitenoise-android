# LaterPageWarmReachTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LaterPageWarmReachTest.kt)

## Invariant

Cards a first page cut short by its budget left unread are read by the next older page before their rows scroll into view, so they first compose Loaded, and a far jump into a window dense with cards reads the cards nearest the message jumped to first.

## Owning primitive or boundary

`warmLaterPageEventCards` in `state/ConversationController.kt`
