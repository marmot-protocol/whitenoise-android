# MdkReferenceDecoderCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/core/MdkReferenceDecoderCoverageTest.kt)

## Invariant

Public event and identity Nostr reference decoding (`note`, `nevent`, `naddr`, `npub`, `nprofile`) routes through `MdkReferenceDecoder` over MarmotKit's `decodeReference` without duplicate production TLV/Bech32 parsers, preserves relay/author/kind hints, rejects secrets (`nsec`) via `SecretRejected` without leaking input, and keeps Compose and Main-thread UI paths (`BubbleContentBlocks`, `MarkdownRenderer`, `ShareChatPickerDialog`, `EmojiSetsScreen`, `OfficialAccounts`, `ConversationEventCardPresentation`) free of synchronous Main-thread UniFFI calls.

## Owning primitive or boundary

`core/MdkReferenceDecoder.kt`, `core/NostrEventReferenceDecoder.kt`, `core/OfficialAccounts.kt`, `core/EmojiSetLink.kt`, `ui/conversation/messages/BubbleEventReferences.kt`
