# TimelineRowReplacementTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/TimelineRowReplacementTest.kt)

## Invariant

A changed authoritative agent row keeps its slot and anchor keys in 50- and 200-row windows and decodes once. Reactions update in place. Row departures, changed presentation IDs and unpublished publication changes use full publication.

## Owning primitive or boundary

`state/ConversationController.kt` and `state/TimelineRowReplacement.kt`
