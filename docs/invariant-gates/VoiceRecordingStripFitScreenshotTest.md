# VoiceRecordingStripFitScreenshotTest

[Test](../../app/src/test/java/dev/ipf/whitenoise/android/ui/conversation/composer/VoiceRecordingStripFitScreenshotTest.kt)

## Invariant

A locked voice take in the real composer at 240, 280, 360 and 412 dp with 200% text, in LTR and RTL, keeps its Lock indicator at full size and its Pause and Resume control at full size with a 48 dp target, all inside the composer and clear of Cancel and Stop; Pause still pauses the take.

## Owning primitive or boundary

`rememberVoiceRecordingSlot` and `RecordingStripPlacement` in `ui/conversation/composer/ComposerVoiceSlots.kt`
