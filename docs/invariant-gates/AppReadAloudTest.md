# AppReadAloudTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/state/AppReadAloudTest.kt)

## Invariant

Refresh keeps a healthy same-package speech connection and can resume speech on a fresh connection while a displaced voice or language check is still blocked. Republishing the attached handle keeps the voice its engine resolved at runtime. An installed saved engine is the only one a search starts, so a failing default engine cannot block it, and White Noise starts no other engine when it fails. An engine Android reports in its place is refused, and one Android does not report stays unverified.

## Owning primitive or boundary

`state/AppReadAloud.kt` and `state/AppReadAloudEngineSearch.kt` engine refresh and `audio/tts/AndroidTtsSpeechEngine.kt`
