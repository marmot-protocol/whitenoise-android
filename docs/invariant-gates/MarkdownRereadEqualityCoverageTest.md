# MarkdownRereadEqualityCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MarkdownRereadEqualityCoverageTest.kt)

## Invariant

Timeline render equality and chat-row folds compare MDK Markdown by content, never with generated `==`, so a reread row or reply preview with unchanged text stays equal to the published one.

## Owning primitive or boundary

`core/MarkdownDocuments.kt` `markdownDocumentsContentEqual`, `state/TimelineRecordRenderEquality.kt` and `state/ChatsControllerRows.kt` `foldChatRow` and `replaceChatRows`
