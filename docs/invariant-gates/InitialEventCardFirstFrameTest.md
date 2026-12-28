# InitialEventCardFirstFrameTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/InitialEventCardFirstFrameTest.kt)

## Invariant

Through the real conversation controller, Markdown hydration and card resolver, a first page that names event cards near the initial viewport stays unpublished until their cache read settles or the tight bounded card budget expires, so cards warmed within budget compose Loaded on their first frame on every open path, never Loading first. A read beyond the bounded card budget still publishes the page at the budget, and a page without viewport-near cards publishes at once.

## Owning primitive or boundary

`state/ConversationController.kt` first-page card hold, `state/ConversationInitialPresentationWarm.kt` card readiness
