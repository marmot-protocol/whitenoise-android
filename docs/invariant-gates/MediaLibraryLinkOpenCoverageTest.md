# MediaLibraryLinkOpenCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/medialibrary/MediaLibraryLinkOpenCoverageTest.kt)

## Invariant

The library Links tab has no row for a link the chat's link check refuses (user-info or backslash authority), shows an accepted link's ASCII host, and opens it only after the shared web-link confirmation; cancel opens nothing. Attachment tabs leave the full history idle until Links opens. When the only link known to Details expires, the newest page is read again. A link found in Details stays visible and actionable while the Links tab awaits older pages, and tab switches preserve that read. The loading status stays visible even when the Links list fills the viewport. No library source launches a message URL itself.

## Owning primitive or boundary

`ui/medialibrary/MediaLibraryUrlTab.kt` `UrlLibraryTab` and `rememberLibraryLinkOpener`, and `ui/medialibrary/SharedLinkHistory.kt` `readSharedLinkHistory`, over `ui/MarkdownRenderer.kt` `parsedOpenableMarkdownLink` and `openMarkdownLink`
