# ForwardLocalAttachmentAvailabilityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/ForwardLocalAttachmentAvailabilityCoverageTest.kt)

## Invariant

Locator-less attachment forward eligibility checks host caches first and probes MarmotKit-retained verified assets in bounded off-main batches without starting network downloads or returning attachment bytes to Kotlin; bubble menus, swipe payload resolution, viewer actions, and batch selection remain forwardable after host memory trims while MDK retains the copy and revoke Forward when native retention drops or the account/runtime changes.

## Owning primitive or boundary

`state/ForwardLocalAttachmentAvailability.kt`, `ui/conversation/media/MediaViewerForwardNativeCache.kt`, `MessageBubbleDerivations.kt`, `MediaViewerMessageActions.kt`, and `ConversationSelectableMessages.kt`
