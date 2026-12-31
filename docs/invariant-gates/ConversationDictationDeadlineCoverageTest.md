# ConversationDictationDeadlineCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/audio/ConversationDictationDeadlineCoverageTest.kt)

## Invariant

Production scheduler records a caller-audio drain deadline of 90 seconds or, if longer, 30 seconds plus five times the pending audio of one request (at most 60 seconds counted, up to 330 seconds), resets it when a chunk is recognized, suppresses replacement 20-second processing timers, and retains the provider-owned 20-second bound; timer calls route through the shared owner.

## Owning primitive or boundary

`audio/ConversationDictationController*.kt` and `audio/ConversationDictationGenerationOwner.kt`
