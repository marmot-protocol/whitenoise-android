# TranslationProtectedSpansCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/TranslationProtectedSpansCoverageTest.kt)

## Invariant

Every translation engine request goes through the privacy gate's protected-span masking (including `OutgoingSecretDetector.secretRanges` for `nsec1`/`ncryptsec1` secrets), so mentions, Nostr references, private keys, links, code and emoji shortcodes never leak or get altered, and `MessageBubble` gates automatic translation through `messageBubbleAutomaticTranslationEligible` so disappearing messages stay manual-only.

## Owning primitive or boundary

`translation/TranslationEngine.kt` `translateWithPrivacyGate`, `translation/ProtectedTranslationSpans.kt`, and `ui/conversation/messages/MessageBubble.kt`
