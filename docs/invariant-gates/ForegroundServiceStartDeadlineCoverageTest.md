# ForegroundServiceStartDeadlineCoverageTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/notifications/ForegroundServiceStartDeadlineCoverageTest.kt)

## Invariant

Every voice-note or dictation `ACTION_START` records its unmet start deadline before any release, the capture adapters never stop the service themselves, and the shared foreground record stops only through `removeForegroundAndStop`, which satisfies a pending deadline with a non-microphone `specialUse` placeholder before calling `stopSelfResult` and detaches foreground only when `stopSelfResult` accepts the stop. TTS promotes before every early stop, never calls a bare `stopSelf()`, and detaches foreground only when `stopSelfResult` accepts the stop.

## Owning primitive or boundary

`notifications/ConversationForegroundRecord.kt`, `audio/VoiceNoteForegroundService.kt`, `audio/ConversationDictationForegroundService.kt` and `audio/tts/TtsPlaybackForegroundService.kt`
