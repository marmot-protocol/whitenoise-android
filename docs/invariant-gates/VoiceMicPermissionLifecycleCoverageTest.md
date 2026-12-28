# VoiceMicPermissionLifecycleCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/VoiceMicPermissionLifecycleCoverageTest.kt)

## Invariant

Voice-note microphone permission requests clear their in-flight flag on every result and launch failure, retry in the same composer while Android can still prompt, and show Settings recovery guidance once Android stops prompting.

## Owning primitive or boundary

`ui/conversation/VoiceMicPermissionLifecycle.kt` and `ui/conversation/ConversationVoiceCapture.kt`
