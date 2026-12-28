# MediaPreviewExclusionCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaPreviewExclusionCoverageTest.kt)

## Invariant

Done in the staged-attachment preview removes exactly the entries unchecked when it was pressed; checked siblings, including repeated picks of one document URI, keep their original identity and order. Removing one copy of a document, from the preview or the composer shelf, releases the prepared bytes its copies share only once no other copy stays staged.

## Owning primitive or boundary

`ApplyPreviewExclusions` in `ui/conversation/media/MediaPreview.kt`, `removeStagedDocumentAt` in `ui/conversation/ConversationMediaDraft.kt`, and the preview (`ConversationMediaDraftHost.kt`) and composer-shelf document removal callbacks that call it
