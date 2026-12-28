# MessageBubbleMetadataFooterCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/MessageBubbleMetadataFooterCoverageTest.kt)

## Invariant

Ordinary and collapsible text bubbles own one bounded warning/footer after recovery controls, with a terminal timestamp and logical trailing placement. The gate reads the rules no rendered test catches: recovery placement when the file or GIF owns the timestamp, failed-send and per-branch inline eligibility, collapsed measurement, warning baselines and last-line direction. `MessageBubbleFooterPlacementTest`, `MessageBubbleMetadataFooterScreenshotTest`, `MessageInlineFooterScreenshotTest` and `RecipientConfirmedMessagePresentationTest` exercise the rest.

## Owning primitive or boundary

`BubbleBodyFooterAndRetry`, `MessageBubbleMetadataFooter` and `MessageBubbleFooter`
