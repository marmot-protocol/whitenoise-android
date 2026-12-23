# MessageTranslationDetectionTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/translation/MessageTranslationDetectionTest.kt)

## Invariant

Automatic translation skips an undetectable message once without a notice and remembers it without its text. A manual retry can show a detection notice while later messages keep translating. Failures affecting the translator still pause automatic translation. Cancelling a manually claimed request leaves detection failures silent on automatic re-entry.

## Owning primitive or boundary

`translation/ConversationTranslationSession.kt` detection caching, manual request ownership and cancellation
