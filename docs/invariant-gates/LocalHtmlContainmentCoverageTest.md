# LocalHtmlContainmentCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/media/LocalHtmlContainmentCoverageTest.kt)

## Invariant

Local HTML enters only a sanitized, network-denying WebView with confirmed external links and disposal.
Received HTML and scripts are read only through the inert in-app reader, never handed to another decoder.
The WebView's own network loads stay blocked. It answers only the page itself and an in-page,
non-main-frame GET for the exact address of a picture the reader re-encoded; everything else gets 403.
The content policy allows pictures only from one random origin made for this opening, never from `data:`
addresses. The sanitizer's tag allowlist is the only barrier against `<link rel=preconnect>` and
`<link rel=dns-prefetch>`: WebView follows them past the content policy, blocked network loads and
request interception. Sender markup never yields `link`, `meta` or `base`; the only `meta` tags are
the reader's own. Base64 picture data is lifted out of the whole file before the sanitizer runs, and
only the isolated decoder's pixels, re-encoded by the app, become a picture response. A
percent-encoded `data:` address in CSS can stay in the page as plain style text. The WebView never
decodes it, because the content policy has no `data:` in `img-src`. Picture responses carry only the
reader's own fixed headers, never one from a download. No request occurs before the user taps Download
pictures, and then only to the named websites and their subdomains.

## Owning primitive or boundary

`ui/conversation/media/LocalHtmlView.kt`, `DocumentAttachmentViewer.kt`, `LocalHtmlResponses.kt`
(`pictureResponse`), `LocalHtmlPolicy.kt` and `LocalHtmlImages.kt` (which pictures a page may show),
`HtmlPictureDecoder.kt` (`ReencodedPicture`), `HtmlPictureDownload.kt` (named websites),
`HtmlDocumentState.kt` (nothing fetched before the tap), `ui/conversation/media/MediaFileAccess.kt`
(`readForTextReader`), `HtmlFileAccess.kt` (`readForHtmlReader`) and `media/VerifiedAttachment.kt`
(`permitsInertReading` grants the read, `permitsPreview` refuses active text for every type)
