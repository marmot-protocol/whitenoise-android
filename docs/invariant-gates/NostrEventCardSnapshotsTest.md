# NostrEventCardSnapshotsTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/nostr/NostrEventCardSnapshotsTest.kt)

## Invariant

A conversation reads MDK's cached cards for its newest parsed messages in batches before their first frame, never parses Markdown itself, keeps only settled hits, and never overwrites a newer resolver state.

## Owning primitive or boundary

`ui/conversation/nostr/NostrEventCardSnapshots.kt` first-frame card warm
