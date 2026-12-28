# ConversationGiphyPickerCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/ConversationGiphyPickerCoverageTest.kt)

## Invariant

The Search GIFs attachment-menu and toolbar launcher renders on frame 1 whenever `ComposerGate.COMPOSER`, foreground ownership, non-editing state, and `window.allowsSend` hold, without waiting for `membersVerified`, block-mirror hydration, or route-transition freeze; routed-away and departing-route (`!LocalControlHandoffEndpointCurrent.current`) taps never latch the sheet open, `GiphySearchSheet` dismisses and clears any pending entry tap whenever launcher eligibility, route target, `transcriptRoutedAway`, or `freezeRoutePresentation` disallows it (while preserving uninterrupted early taps), and `sendPickedGiphy` delegates delivery to `ConversationController.send` (`consumeReply = false, allowEdit = false`) while approving the URL for session reuse only inside `onAccepted` via `approveSessionGiphyIfOwned`.

## Owning primitive or boundary

`ui/conversation/ConversationGiphyPicker.kt` `giphyPickerLauncherAvailable`, `rememberConversationGiphyPicker` and `sendPickedGiphy`
