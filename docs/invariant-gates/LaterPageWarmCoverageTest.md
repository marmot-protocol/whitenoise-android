# LaterPageWarmCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/LaterPageWarmCoverageTest.kt)

## Invariant

A later page naming more than 32 cards has every card read, so all compose Loaded; a read cut short at the budget applies the page then with its one parse and its nearest cards read first and composed Loaded; a message edited from one card to another while its first card is read has the new card read too, so it composes Loaded; and a read whose binding call returns only after the budget is dropped yet still reports its binding time in `event_card_page_warm`.

## Owning primitive or boundary

`warmLaterPageEventCards` in `state/ConversationController.kt`
