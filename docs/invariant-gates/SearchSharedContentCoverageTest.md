# SearchSharedContentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/SearchSharedContentCoverageTest.kt)

## Invariant

General and in-chat search find captions and accepted attachment filenames through the same retained-history pages. All attachment types and typed web links use the same content filters. The merged cursor respects tie order, avoids duplicate messages, and keeps unavailable rows and inline artwork out.

## Owning primitive or boundary

`ui/chats/GlobalSearchResultsRead.kt`, `ui/chats/GlobalSearchResultsQuery.kt`, `ui/conversation/ConversationHistorySearch.kt`, `state/MessageBodySearchSupport.kt`
