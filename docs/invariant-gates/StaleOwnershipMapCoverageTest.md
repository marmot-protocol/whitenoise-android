# StaleOwnershipMapCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/StaleOwnershipMapCoverageTest.kt)

## Invariant

Long-lived session and process maps (reader-parked downloads, emoji upload locks, outgoing draft conversations, voice-note session bookkeeping, conversation scroll snapshots, sticker failures) drop entries whose account, session or last user is gone instead of growing for the life of the process.

## Owning primitive or boundary

`AppState.readerParkedDownloads`, `EmojiUploadCache`, `OutgoingDraftRegistry`, `VoiceNoteSessionOwner`, `ConversationScrollSnapshots`, `StickerAssetCache`
