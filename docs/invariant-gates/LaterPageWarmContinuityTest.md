# LaterPageWarmContinuityTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LaterPageWarmContinuityTest.kt)

## Invariant

While a later page's cards are read, the transcript stays continuous: a far jump keeps the previous messages until the jumped-to window shows complete in one frame, never a blank one, the landing returns with its target on screen, the reader's own send stays visible while a window carrying its echo is read, and a newer window installed during the read has its own card rows read too, so they also first compose Loaded.

## Owning primitive or boundary

`warmLaterPageEventCards` in `state/ConversationController.kt` and its call sites
