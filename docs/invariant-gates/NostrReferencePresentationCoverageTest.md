# NostrReferencePresentationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrReferencePresentationCoverageTest.kt)

## Invariant

An event a card represents shows once: references that only repeat it leave the prose, Copy reference returns it in full, and prose, meaningful labels, web links, profiles and references past the card cap stay. The production bubble body is exercised directly; the hide set's `remember` key, the cards' reference list and the ban on other surfaces hiding references still read source.

## Owning primitive or boundary

`ui/conversation/messages/BubbleContentBlocks.kt` body and cards, `ui/MarkdownRenderer.kt`
