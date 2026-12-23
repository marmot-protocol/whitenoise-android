# SharedLinkHistoryCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/SharedLinkHistoryCoverageTest.kt)

## Invariant

Shared Links reads retained local history beyond empty recent pages, follows the complete time-and-message cursor through timestamp ties, and lists the same typed web links the user can open from chat. The first matching page is offered before the scan waits for an older page. If every offered link is withdrawn, a later matching page can provide the first visible rows. Deleted, invalidated, locally hidden, expired and foreign-chat rows stay out. A stalled cursor fails instead of claiming the history is complete. An older edit refreshes the list without rescanning for receipts.

## Owning primitive or boundary

`ui/medialibrary/SharedLinkHistory.kt`, `core/DiscoverableWebLinks.kt`
