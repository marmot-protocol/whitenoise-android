# FocusedMessageImeBoundsCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/messages/FocusedMessageImeBoundsCoverageTest.kt)

## Invariant

A height-bounded focused text preview is fitted from measured content: wherever one excerpt line, the warning and the timestamp/status footer fit, the excerpt shows whole lines, the warning keeps its full height and the footer stays fully visible; the excerpt shortens first, then the quote and then the sender label yield whole. A bounded body gives up a dropped footer's row unless it fits on one line beside the footer. Captioned media and frames shorter than that minimum are not covered.

## Owning primitive or boundary

`BubbleFooterLayout`, `FocusedTextMessagePreview`, `FocusedTextBudgetLayout` and `ExcerptAboveWarning`
