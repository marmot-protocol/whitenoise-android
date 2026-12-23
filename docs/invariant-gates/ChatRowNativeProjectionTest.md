# ChatRowNativeProjectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/chats/ChatRowNativeProjectionTest.kt)

## Invariant

The native preview owns draft precedence, including attachment-only drafts. Only complete draft mentions reach profile decoding, and display labels preserve the surrounding draft text. Global Search preserves a mention crossed by the left snippet edge and aligns the highlight on the matched text.

## Owning primitive or boundary

`ui/chats/ChatRowNativePreview.kt`, `ChatRowDraftMentions.kt`, `GlobalSearchResultsQuery.kt`, and `core/ChatListMessageSearch.kt`
