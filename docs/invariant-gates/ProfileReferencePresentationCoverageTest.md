# ProfileReferencePresentationCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/ProfileReferencePresentationCoverageTest.kt)

## Invariant

Parsed profile identities share viewing-account private nicknames, public-name and compact-key fallbacks, canonical tap targets, and active read-aloud speech snapshots across Markdown bubbles, chat-row previews, notifications, and speech without broadening semantic self-mention detection.

## Owning primitive or boundary

`mentionDisplayName`, `mentionDisplayNameFor`, `markdownNostrEntityDisplay`, `markdownDocumentProfileReferenceBech32s`, `resolveNotificationPreviewText`
