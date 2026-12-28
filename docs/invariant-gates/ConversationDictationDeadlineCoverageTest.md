# ConversationDictationDeadlineCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationDeadlineCoverageTest.kt)

## Invariant

Production scheduler records one 90-second caller-audio drain, suppresses replacement 20-second processing timers, and retains the provider-owned 20-second bound; timer calls route through the shared owner.

## Owning primitive or boundary

`audio/ConversationDictationController*.kt` and `audio/ConversationDictationGenerationOwner.kt`
