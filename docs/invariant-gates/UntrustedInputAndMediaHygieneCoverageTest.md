# UntrustedInputAndMediaHygieneCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/UntrustedInputAndMediaHygieneCoverageTest.kt)

## Invariant

Markdown link confirmation catches plain-word labels, path/host/scheme/port mismatches, ASCII punctuation boundaries, alphanumeric final labels, single-label scheme authorities, and zero-width-split schemes, skipping confirmation only for exact ASCII `http(s)` URL labels; Kind-1201 agent items sanitize all untrusted text fields and cap array/string sizes without silently truncating below the 64 KB item limit; secret agent question inputs hold `SecureSecretSurface()` when a secret text field renders, `TextObfuscationMode.Hidden`, and lifecycle/disposal buffer clearing; Nostr card text and contact-card parsers strip unsafe bidi/format/control characters; Play builds refuse peer APK candidates before invoking `ZipFile`; outgoing recompressed JPEG filenames are sanitized before `.jpg` normalization; `ImageSearchCache.shared` clears on account switch, sign-out, and wipe; and lossless JPEG stripping drops APP1, non-ICC APP2, APP3–APP13, non-Adobe APP14, APP15, and COM segments while keeping APP0 JFIF, APP2 `ICC_PROFILE\0`, and valid 12-byte Adobe APP14 color transforms.

## Owning primitive or boundary

`ui/MarkdownLinkSafety.kt`, `core/agent/AgentItemBodyParser.kt`, `core/agent/AgentItemReader.kt`, `ui/conversation/agent/AgentQuestionCard.kt`, `ui/conversation/agent/AgentQuestionSend.kt`, `ui/conversation/nostr/NostrEventTextSanitizer.kt`, `ui/conversation/share/ReceivedContactIntents.kt`, `ui/conversation/share/ContactShare.kt`, `ui/conversation/media/AttachmentExternalOpen.kt`, `ui/conversation/ConversationAttachmentReader.kt`, `media/ImageSearchCache.kt`, `state/AppState.kt`, `media/ImageContainerBytes.kt`
