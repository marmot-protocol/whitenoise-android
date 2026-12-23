# MainThreadNpubCacheCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/MainThreadNpubCacheCoverageTest.kt)

## Invariant

Compose/UI identity display readers (`npubForDisplay`, `shortNpub`, `networkDisplayName`, `mentionDisplayName`, `nostrEntityAccountIdHex`, `accountIdHexForMention`, `profileReferenceAccountIdHex`, `isRosterMember`) stay strictly cache-only on Main with zero synchronous FFI or `runBlocking` calls on cache misses; misses trigger one deduplicated off-main warm guarded by `profileCacheLifetime` that bumps narrow Compose revisions on completion, and member snapshot and timeline row preparation pre-warm member npubs and mention account IDs off Main.

## Owning primitive or boundary

`state/AppProfileReaders.kt`, `state/AppProfileIdentityWarming.kt`, `state/WindowApplyMode.kt`, `state/ConversationControllerTimelinePage.kt`, `state/ConversationControllerRoster.kt`, `state/ChatsControllerMemberSnapshots.kt`
